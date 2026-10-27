(ns ca.jhuo.harness.effect-http
  "Explicit origin/method grants and host-only credential injection. No redirects."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.schema :as schema]
            [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers HttpTimeoutException]
           [java.time Duration]
           [java.util.concurrent Callable Future FutureTask TimeUnit TimeoutException ExecutionException]))

(def allowed-methods #{"GET" "HEAD" "POST" "PUT" "PATCH" "DELETE" "OPTIONS"})
(def defaults {:timeout-ms 30000 :response-bytes 262144})
(def ^:private forbidden-headers
  #{"authorization" "proxy-authorization" "cookie" "host" "connection" "content-length"
    "transfer-encoding" "upgrade" "expect"})
(defn- fail! [code] (throw (ex-info "HTTP effect rejected" {:error/type code})))

(defn- uri! [value]
  (try
    (let [uri (URI. ^String value)]
      (when-not (and (#{"http" "https"} (some-> (.getScheme uri) str/lower-case))
                     (seq (.getHost uri)) (nil? (.getRawUserInfo uri)) (nil? (.getRawFragment uri))
                     (or (= -1 (.getPort uri)) (<= 1 (.getPort uri) 65535)))
        (fail! :http/url))
      uri)
    (catch Exception _ (fail! :http/url))))

(defn- origin [^URI uri]
  (let [scheme (str/lower-case (.getScheme uri)) port (.getPort uri)]
    (str scheme "://" (str/lower-case (.getHost uri))
         (when-not (or (= -1 port) (= port (if (= "https" scheme) 443 80))) (str ":" port)))))

(defn- header-name? [value]
  (and (string? value) (<= 1 (count value) 100) (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" value)))
(defn- header-value? [value]
  (and (string? value) (<= (count value) 8192) (not (re-find #"[\r\n\x00-\x08\x0b\x0c\x0e-\x1f\x7f]" value))))

(defn configure! [options]
  (when-not (and (map? options) (every? #{:origins :timeout-ms :response-bytes} (keys options))
                 (map? (:origins options)) (<= 1 (count (:origins options)) 32))
    (fail! :http/config))
  (let [config (merge defaults options)
        _ (when-not (and (integer? (:timeout-ms config)) (<= 1 (:timeout-ms config) 300000)
                          (integer? (:response-bytes config)) (<= 1 (:response-bytes config) 1048576))
            (fail! :http/config))
        origins
        (mapv (fn [[url grant]]
                (let [uri (uri! url) credential (:credential grant)]
                  (when-not (and (#{"" "/"} (.getRawPath uri)) (nil? (.getRawQuery uri))
                                 (map? grant) (every? #{:methods :credential} (keys grant))
                                 (vector? (:methods grant)) (seq (:methods grant))
                                 (every? allowed-methods (:methods grant))
                                 (= (count (:methods grant)) (count (distinct (:methods grant)))))
                    (fail! :http/config))
                  (when (and credential
                             (not (and (map? credential) (= #{:env :header :prefix} (set (keys credential)))
                                        (string? (:env credential)) (re-matches #"[A-Za-z_][A-Za-z0-9_]{0,127}" (:env credential))
                                        (header-name? (:header credential))
                                        (not (contains? (disj forbidden-headers "authorization") (str/lower-case (:header credential))))
                                        (header-value? (:prefix credential)))))
                    (fail! :http/credential-config))
                  [(origin uri) (assoc grant :methods (vec (sort (:methods grant))))])) (:origins config))]
    (when-not (= (count origins) (count (distinct (map first origins)))) (fail! :http/config))
    (assoc config :origins (into (sorted-map) origins))))

(def descriptor
  {:description "Perform one HTTP request to a host-granted origin/method. No redirects. Credentials are supplied only by the host. A non-idempotent request interrupted after sending has status unknown and is never automatically resent."
   :input-schema (contracts/object-schema
                  {:url {:type "string" :minLength 1 :maxLength 8192}
                   :method {:type "string" :enum (vec (sort allowed-methods))}
                   :body {:type "string" :maxLength 262144} :headers {:type "object"}} [:url :method])
   :output-schema (contracts/object-schema
                   {:status {:type "string" :enum ["completed" "unknown"]}
                    :status_code {:type "integer" :minimum 100 :maximum 599}
                    :body {:type "string"} :truncated {:type "boolean"}
                    :recovered {:type "boolean"} :reason {:type "string"}}
                   [:status :recovered])
   :recovery :reconcile :managed? true :adapter :http/request :recover-adapter :http/recover
   :prepare-adapter :http/prepare})

(defn prepare! [config arguments]
  (schema/validate! (:input-schema descriptor) arguments)
  (let [uri (uri! (:url arguments)) grant (get-in config [:origins (origin uri)])
        headers (get (schema/json-value arguments) "headers" {})
        credential-header (some-> grant :credential :header str/lower-case)]
    (when-not grant (fail! :http/origin-denied))
    (when-not (contains? (set (:methods grant)) (:method arguments)) (fail! :http/method-denied))
    (when-not (and (<= (count headers) 16)
                   (= (count headers) (count (distinct (map str/lower-case (keys headers)))))
                   (every? (fn [[k v]] (and (header-name? k) (header-value? v)
                                            (not (contains? forbidden-headers (str/lower-case k)))
                                            (not= credential-header (str/lower-case k)))) headers))
      (fail! :http/headers))
    (when (or (> (alength (files/utf8 (or (:body arguments) ""))) 262144)
              (and (#{"GET" "HEAD"} (:method arguments)) (contains? arguments :body)))
      (fail! :http/body))
    ;; This value is durable. It contains references, never resolved credentials.
    {:url (str uri) :origin (origin uri) :method (:method arguments)
     :headers headers :body (:body arguments)}))

(defn- check-request! [context]
  (driver/check-context! context)
  (when (>= ((or (:clock context) #(System/currentTimeMillis))) (:http/deadline-ms context))
    (fail! :http/timeout)))

(defn- await! [^Future pending context]
  (loop []
    (check-request! context)
    (let [result (try [:done (.get pending 10 TimeUnit/MILLISECONDS)]
                      (catch TimeoutException _ [:waiting])
                      (catch ExecutionException e (throw (.getCause e))))]
      (if (= :done (first result)) (second result) (recur)))))

(defn- read-body! [^InputStream input limit context]
  (let [task (FutureTask.
              ^Callable
              (fn []
                (with-open [output (ByteArrayOutputStream.)]
                  (let [buffer (byte-array 8192)]
                    (loop [remaining (inc limit)]
                      (let [n (.read input buffer 0 (min remaining (alength buffer)))]
                        (when (pos? n)
                          (.write output buffer 0 n)
                          (when (> remaining n) (recur (- remaining n)))))))
                  (.toByteArray output))))
        thread (doto (Thread. task "http-effect-body") (.setDaemon true) (.start))]
    (try (await! task context)
         (finally
           (.close input)
           (when-not (.isDone task) (.cancel task true))
           (when (.isAlive thread) (.interrupt thread))))))

(defn- redact [text secret truncated?]
  (if-not secret text
    (let [prefix-size (when truncated?
                        (first (filter #(str/ends-with? text (subs secret 0 %))
                                       (range (min (count text) (dec (count secret))) 0 -1))))
          text (if prefix-size (str (subs text 0 (- (count text) prefix-size)) "[REDACTED]") text)]
      (str/replace text secret "[REDACTED]"))))

(defn execute!
  ([config command context recovering?] (execute! config command context recovering? #(System/getenv %)))
  ([config command context recovering? credential]
   (let [{:keys [url origin method headers body]} (:tool/input command)
         safe? (contains? #{"GET" "HEAD"} method)]
     (if (and recovering? (not safe?))
       {:status "unknown" :recovered true :reason "interrupted"}
       (let [_ (driver/check-context! context)
             auth (get-in config [:origins origin :credential])
             secret (when auth (credential (:env auth)))
             _ (when (and auth (or (str/blank? secret) (not (header-value? (str (:prefix auth) secret)))))
                 (fail! :http/credential-unavailable))
             clock (or (:clock context) #(System/currentTimeMillis))
             context (assoc context :http/deadline-ms (+ (clock) (:timeout-ms config)))
             client (-> (HttpClient/newBuilder) (.followRedirects HttpClient$Redirect/NEVER)
                        (.connectTimeout (Duration/ofMillis (:timeout-ms config))) (.build))
             builder (-> (HttpRequest/newBuilder (URI. url))
                         (.timeout (Duration/ofMillis (:timeout-ms config)))
                         (.method method (if body (HttpRequest$BodyPublishers/ofString body)
                                             (HttpRequest$BodyPublishers/noBody))))
             _ (doseq [[k v] headers] (.header builder k v))
             _ (when auth (.header builder (:header auth) (str (:prefix auth) secret)))
             pending (atom nil)]
         (try
           (check-request! context)
           (reset! pending (.sendAsync client (.build builder) (HttpResponse$BodyHandlers/ofInputStream)))
           (let [response (await! @pending context)
                 bytes (read-body! (.body response) (:response-bytes config) context)
                 count (min (alength bytes) (:response-bytes config))
                 text (String. bytes 0 count java.nio.charset.StandardCharsets/UTF_8)
                 text (redact text secret (> (alength bytes) count))]
             {:status "completed" :status_code (.statusCode response) :body text
              :truncated (> (alength bytes) count) :recovered recovering?})
           (catch Exception e
             (let [code (or (:error/type (ex-data e)) (when (instance? HttpTimeoutException e) :http/timeout) :http/transport)]
               (if (and @pending (not safe?))
                 {:status "unknown" :recovered recovering? :reason (name code)}
                 (throw (ex-info "HTTP effect failed" {:error/type code})))))
           (finally
             (when @pending (.cancel ^Future @pending true))
             (.shutdownNow client))))))))

(defn plugin [config]
  {:plugin/id :seed/http :program {:components {} :wiring {} :entries #{}} :handlers {}
   :contributions {:http {:target :harness/tools :value {:key "http_request" :value descriptor}}}
   :adapters {:http/prepare (fn [{:keys [command]}] (prepare! config (:arguments command)))
              :http/request (fn [{:keys [command context]}] (execute! config command context false))
              :http/recover (fn [{:keys [command context]}] (execute! config command context true))}})
