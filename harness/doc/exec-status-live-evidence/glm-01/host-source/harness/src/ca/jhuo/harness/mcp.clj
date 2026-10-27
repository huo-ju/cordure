(ns ca.jhuo.harness.mcp
  "An explicitly configured MCP 2025-11-25 tools client. No request replay.
  Stdio and Streamable HTTP share bounded messages and cancellation semantics."
  (:require [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jsonrpc :as wire]
            [ca.jhuo.harness.schema :as schema]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.walk :as walk])
  (:import [java.io InputStream ByteArrayOutputStream]
           [java.lang ProcessHandle]
           [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets CodingErrorAction]
           [java.nio.file Files LinkOption]
           [java.time Duration]
           [java.util UUID]
           [java.util.concurrent ArrayBlockingQueue Callable Future FutureTask TimeUnit TimeoutException ExecutionException]))

(def protocol-version "2025-11-25")
(def defaults {:timeout-ms 30000 :response-bytes 1048576 :protocol-version protocol-version})

(defn- fail! [code & [data]]
  (throw (ex-info "MCP operation failed" (merge {:error/type code} data))))
(defn- env-name? [s] (and (string? s) (boolean (re-matches #"[A-Za-z_][A-Za-z0-9_]{0,127}" s))))
(defn- safe-header? [s] (and (string? s) (<= (count s) 8192) (not (re-find #"[\x00-\x1f\x7f]" s))))
(defn- daemon [name f] (doto (Thread. ^Runnable f name) (.setDaemon true) (.start)))

(defn configure! [options]
  (when-not (and (map? options)
                 (every? #{:transport :argv :directory :env-refs :url :credential :allow-http?
                           :timeout-ms :response-bytes :protocol-version} (keys options)))
    (fail! :mcp/config))
  (let [config (merge defaults options)]
    (when-not (and (= protocol-version (:protocol-version config))
                   (integer? (:timeout-ms config)) (<= 1 (:timeout-ms config) 300000)
                   (integer? (:response-bytes config)) (<= 1024 (:response-bytes config) 4194304))
      (fail! :mcp/config))
    (case (:transport config)
      "stdio"
      (let [argv (:argv config) directory (:directory config)]
        (when-not (and (vector? argv) (<= 1 (count argv) 128)
                       (every? #(and (string? %) (<= (count %) 8192) (not (str/includes? % "\u0000"))) argv)
                       (seq (first argv)) (.isAbsolute (files/path (first argv)))
                       (string? directory) (.isAbsolute (files/path directory))
                       (Files/isDirectory (files/path directory) (make-array LinkOption 0))
                       (not-any? #(contains? config %) [:url :credential :allow-http?])
                       (map? (get config :env-refs {})) (<= (count (:env-refs config)) 32)
                       (every? (fn [[k v]] (and (env-name? k) (env-name? v))) (:env-refs config)))
          (fail! :mcp/config))
        (assoc config :directory (str (.toRealPath (files/path directory) (make-array LinkOption 0)))
               :env-refs (get config :env-refs {})))
      "http"
      (let [uri (try (URI. ^String (:url config)) (catch Exception _ (fail! :mcp/config)))
            auth (:credential config)]
        (when-not (and (or (= "https" (.getScheme uri))
                           (and (= "http" (.getScheme uri)) (true? (:allow-http? config))))
                       (seq (.getHost uri)) (nil? (.getRawUserInfo uri)) (nil? (.getRawFragment uri))
                       (or (= -1 (.getPort uri)) (<= 1 (.getPort uri) 65535))
                       (not-any? #(contains? config %) [:argv :directory :env-refs]))
          (fail! :mcp/config))
        (when (and auth
                   (not (and (map? auth) (= #{:env :prefix} (set (keys auth)))
                              (env-name? (:env auth)) (safe-header? (:prefix auth)))))
          (fail! :mcp/credential-config))
        config)
      (fail! :mcp/config))))

(defn- secret! [credential env]
  (let [value (credential env)]
    (when-not (and (string? value) (seq value) (<= (count value) 8192)
                   (not (str/includes? value "\u0000")))
      (fail! :mcp/credential-unavailable))
    value))

(defn- redact [value secrets]
  (walk/postwalk
   (fn [x]
     (let [replace-text #(reduce (fn [text secret] (str/replace text secret "[REDACTED]")) % secrets)]
       (cond (string? x) (replace-text x)
             (keyword? x) (keyword (replace-text (schema/json-value x)))
             :else x))) value))

(defn- context [config supplied]
  (let [deadline (+ (System/currentTimeMillis) (:timeout-ms config))]
    (assoc supplied :deadline-ms (min deadline (or (:deadline-ms supplied) Long/MAX_VALUE)))))

(defn- await! [^Future pending ctx]
  (loop []
    (driver/check-context! ctx)
    (let [value (try [:value (.get pending 10 TimeUnit/MILLISECONDS)]
                     (catch TimeoutException _ [:waiting])
                     (catch ExecutionException e (throw (.getCause e))))]
      (if (= :value (first value)) (second value) (recur)))))

(defn- response! [message id]
  (when-not (and (map? message) (= "2.0" (:jsonrpc message)) (= id (:id message))
                 (not (contains? message :method))
                 (not= (contains? message :error) (contains? message :result)))
    (fail! :mcp/protocol))
  (if (contains? message :error)
    (let [error (:error message)]
      (when-not (and (map? error) (integer? (:code error)) (string? (:message error)))
        (fail! :mcp/protocol))
      ;; Remote error text is untrusted; retain the code without logging secrets.
      (fail! :mcp/remote-error {:remote-code (:code error)}))
    (:result message)))

(defn- notice! [changed? message notify!]
  (when (= "notifications/tools/list_changed" (:method message)) (reset! changed? true))
  (when (and notify! (#{"notifications/progress" "notifications/message"} (:method message)))
    (try (notify! (select-keys message [:method :params])) (catch Exception _ nil))))

(defn- kill! [^Process process]
  (with-open [children (.descendants (.toHandle process))]
    (doseq [child (reverse (.toList children))] (.destroyForcibly ^ProcessHandle child)))
  (.destroyForcibly process)
  (.waitFor process 2 TimeUnit/SECONDS))

(defn- stdio! [config credential changed? notify! unit]
  (let [resolved (into {} (map (fn [[k env]] [k (secret! credential env)]) (:env-refs config)))
        secrets (vec (vals resolved))
        child-env (merge {"PATH" "/usr/local/bin:/usr/bin:/bin" "LANG" "C.UTF-8"} resolved)
        launcher-env (merge (containment/launcher-environment) child-env)
        classpath (str/join java.io.File/pathSeparator
                           (map #(str (.toAbsolutePath (files/path %)))
                                (str/split (System/getProperty "java.class.path")
                                           (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))))
        prefix (containment/service-args unit {:memory-bytes 1073741824 :tasks 128 :cpu-percent 100
                                               :file-bytes 67108864 :open-files 256} nil)
        argv (vec (concat (butlast prefix) [(str "--working-directory=" (:directory config))]
                          (map #(str "--setenv=" %) (sort (keys child-env)))
                          ["--" (str (.resolve (files/path (System/getProperty "java.home")) "bin/java"))
                           "-Xmx128m" "-cp" classpath "clojure.main" "-m" "ca.jhuo.harness.service-launcher"
                           (str/join "," (sort (keys child-env)))] (:argv config)))
        builder (doto (ProcessBuilder. ^java.util.List argv)
                  (.directory (.toFile (files/path (:directory config)))))
        _ (.clear (.environment builder))
        _ (.putAll (.environment builder) launcher-env)
        process (.start builder)
        pending (atom {}) closed? (atom false)
        outgoing (ArrayBlockingQueue. 64)
        send! (fn [value]
                (when (or @closed? (not (.offer outgoing (wire/encode-frame value))))
                  (fail! :mcp/disconnected)))
        disconnect! (fn []
                      (when (compare-and-set! closed? false true)
                        (doseq [[_ answer] @pending] (deliver answer {:disconnected true}))))]
    ;; Diagnostics are drained but are not persisted or exposed: child stderr can
    ;; contain credentials. Protocol results are redacted before leaving the client.
    (daemon "mcp-stderr" #(try (with-open [in (.getErrorStream process)]
                                (let [bytes (byte-array 4096)] (while (pos? (.read in bytes)))))
                             (catch Exception _ nil)))
    (daemon "mcp-writer"
            #(try
               (with-open [out (.getOutputStream process)]
                 (while (not @closed?)
                   (when-let [bytes (.poll outgoing 100 TimeUnit/MILLISECONDS)]
                     (.write out ^bytes bytes) (.flush out))))
               (catch Exception _ (disconnect!))))
    (daemon "mcp-reader"
            #(try
               (with-open [in (.getInputStream process)]
                 (loop []
                   (when-not @closed?
                     (if-let [frame (wire/read-frame! in (:response-bytes config))]
                       (do
                         (when (:error frame) (fail! :mcp/protocol))
                         (let [message (redact (:value frame) secrets)]
                           (when-not (and (map? message) (= "2.0" (:jsonrpc message))) (fail! :mcp/protocol))
                           (cond
                             (:method message)
                             (if (contains? message :id)
                               (send! (if (= "ping" (:method message))
                                        (wire/response (:id message) {})
                                        (wire/error-response (:id message) -32601 "Client capability is unavailable")))
                               (notice! changed? message notify!))
                             (contains? message :id)
                             (when-let [answer (get @pending (:id message))] (deliver answer {:message message}))
                             :else (fail! :mcp/protocol)))
                         (recur))
                       (disconnect!)))))
               (catch Exception _ (disconnect!))))
    {:alive? #(and (not @closed?) (.isAlive process))
     :notify! #(send! (wire/notification %1 %2))
     :request!
     (fn [method params supplied]
       (let [id (str (UUID/randomUUID)) answer (promise) ctx (context config supplied)]
         (driver/check-context! ctx)
         (swap! pending (fn [entries]
                          (when (>= (count entries) 32) (fail! :mcp/capacity))
                          (assoc entries id answer)))
         (try
           (send! {:jsonrpc "2.0" :id id :method method :params params})
           (loop []
             (driver/check-context! ctx)
             (let [value (deref answer 10 ::waiting)]
               (cond (= ::waiting value) (recur)
                     (:disconnected value) (fail! :mcp/disconnected)
                     :else (response! (:message value) id))))
           (catch Exception e
             (when (and (not= "initialize" method) (not (realized? answer)))
               (try (send! (wire/notification "notifications/cancelled" {:requestId id :reason "Request stopped"}))
                    (catch Exception _ nil)))
             (throw e))
           (finally (swap! pending dissoc id)))))
     :close!
     (fn []
       (disconnect!)
       (daemon "mcp-close-input" #(try (.close (.getOutputStream process)) (catch Exception _ nil)))
       (when-not (.waitFor process 250 TimeUnit/MILLISECONDS) (kill! process))
       (containment/ensure-stopped! unit (containment/launcher-environment)))}))

(defn- read-bytes! [^InputStream in limit]
  (with-open [out (ByteArrayOutputStream.)]
    (let [buffer (byte-array 8192)]
      (loop [total 0]
        (let [n (.read in buffer)]
          (when (pos? n)
            (when (> (+ total n) limit) (fail! :mcp/response-size))
            (.write out buffer 0 n)
            (recur (+ total n))))))
    (.toByteArray out)))

(defn- utf8! [bytes]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))]
    (str (.decode decoder (ByteBuffer/wrap bytes)))))

(defn- http! [config credential changed? notify!]
  (let [client (-> (HttpClient/newBuilder) (.followRedirects HttpClient$Redirect/NEVER)
                   (.connectTimeout (Duration/ofMillis (:timeout-ms config))) (.build))
        session (atom nil) initialized? (atom false) closed? (atom false)
        auth (:credential config)
        secret (when auth (secret! credential (:env auth)))
        _ (when (and auth (not (safe-header? (str (:prefix auth) secret)))) (fail! :mcp/credential-unavailable))
        secrets (if secret [secret] [])
        active (atom #{})
        request
        (fn [method value timeout]
          (when @closed? (fail! :mcp/disconnected))
          (let [builder (-> (HttpRequest/newBuilder (URI. (:url config)))
                            (.timeout (Duration/ofMillis timeout))
                            (.header "Accept" "application/json, text/event-stream")
                            (.header "Content-Type" "application/json")
                            (.method method (if value (HttpRequest$BodyPublishers/ofString (json/write-str (schema/json-value value)))
                                                (HttpRequest$BodyPublishers/noBody))))]
            (when @initialized? (.header builder "MCP-Protocol-Version" protocol-version))
            (when @session (.header builder "Mcp-Session-Id" @session))
            (when auth (.header builder "Authorization" (str (:prefix auth) secret)))
            (.build builder)))
        post-notice!
        (fn [value]
          (let [pending (.sendAsync client (request "POST" value 1000) (HttpResponse$BodyHandlers/discarding))]
            (try (.statusCode (.get pending 250 TimeUnit/MILLISECONDS))
                 (catch Exception _ nil)
                 (finally (.cancel pending true)))))
        receive!
        (fn [message id]
          (when-not (and (map? message) (= "2.0" (:jsonrpc message))) (fail! :mcp/protocol))
          (if (:method message)
            (do
              (if (contains? message :id)
                (post-notice! (if (= "ping" (:method message)) (wire/response (:id message) {})
                                 (wire/error-response (:id message) -32601 "Client capability is unavailable")))
                (notice! changed? message notify!))
              nil)
            (when (= id (:id message)) {:value (response! message id)})))
        parse-response!
        (fn [response id]
          (let [status (.statusCode response)
                content-type (str/lower-case (or (.orElse (.firstValue (.headers response) "content-type") nil) ""))]
            (when-not (= 200 status)
              (.close ^InputStream (.body response))
              (fail! (if (= 404 status) :mcp/session-expired :mcp/http-status) {:status status}))
            (when-let [sid (.orElse (.firstValue (.headers response) "mcp-session-id") nil)]
              (when-not (and (<= 1 (count sid) 256) (re-matches #"[\x21-\x7e]+" sid)
                             (or (nil? @session) (= sid @session))) (fail! :mcp/session-id))
              (reset! session sid))
            (with-open [in ^InputStream (.body response)]
              (cond
                (str/starts-with? content-type "application/json")
                (response! (redact (schema/read-json (utf8! (read-bytes! in (:response-bytes config)))) secrets) id)
                (str/starts-with? content-type "text/event-stream")
                ;; Bound each line, each event and the entire response stream. Read
                ;; bytewise so an unterminated line cannot allocate unbounded memory.
                (let [line (ByteArrayOutputStream.)]
                  (loop [total 0 data [] size 0]
                    (when (> total (* 8 (:response-bytes config))) (fail! :mcp/response-size))
                    (let [b (.read in)]
                      (when (= -1 b) (fail! :mcp/disconnected))
                      (if (= 10 b)
                        (let [text (str/replace (utf8! (.toByteArray line)) #"\r$" "")
                              _ (.reset line)]
                          (cond
                            (empty? text)
                            (if (seq data)
                              (if-let [result (receive! (redact (schema/read-json (str/join "\n" data)) secrets) id)]
                                (:value result)
                                (recur (inc total) [] 0))
                              (recur (inc total) [] 0))
                            (str/starts-with? text "data:")
                            (let [part (str/replace (subs text 5) #"^ " "") after (+ size (count part))]
                              (when (> after (:response-bytes config)) (fail! :mcp/response-size))
                              (recur (inc total) (conj data part) after))
                            :else (recur (inc total) data size)))
                        (do
                          (when (>= (.size line) (:response-bytes config)) (fail! :mcp/response-size))
                          (.write line b)
                          (recur (inc total) data size))))))
                :else (fail! :mcp/content-type)))))]
    {:alive? #(not @closed?)
     :notify! (fn [method params]
                (when (= method "notifications/initialized") (reset! initialized? true))
                (let [status (post-notice! (wire/notification method params))]
                  (when (and (= method "notifications/initialized") (not= 202 status))
                    (fail! :mcp/initialization))))
     :request!
     (fn [method params supplied]
       (let [id (str (UUID/randomUUID)) ctx (context config supplied)
             pending (atom nil) body (atom nil) parsing (atom nil)]
         (driver/check-context! ctx)
         (try
           (let [future (.sendAsync client (request "POST" {:jsonrpc "2.0" :id id :method method :params params}
                                                     (:timeout-ms config)) (HttpResponse$BodyHandlers/ofInputStream))]
             (reset! pending future)
             (swap! active conj future)
             (let [response (await! future ctx)
                   _ (reset! body (.body response))
                   task (FutureTask. ^Callable #(parse-response! response id))]
               (reset! parsing task)
               (daemon "mcp-http-response" task)
               (await! task ctx)))
           (catch Exception e
             (when (and @pending (not= "initialize" method))
               (try (post-notice! (wire/notification "notifications/cancelled" {:requestId id :reason "Request stopped"}))
                    (catch Exception _ nil)))
             (throw e))
           (finally
             (when @body (.close ^InputStream @body))
             (when @parsing (.cancel ^Future @parsing true))
             (when @pending (.cancel ^Future @pending true) (swap! active disj @pending))))))
     :close!
     (fn []
       (when-not @closed?
         (let [delete (when @session (request "DELETE" nil 1000))]
           (when (compare-and-set! closed? false true)
             (doseq [future @active] (.cancel ^Future future true))
             (when delete
               (let [pending (.sendAsync client delete (HttpResponse$BodyHandlers/discarding))]
                 (try (.get pending 250 TimeUnit/MILLISECONDS)
                      (catch Exception _ nil)
                      (finally (.cancel pending true)))))
             (.shutdownNow client)))))}))

(defn open!
  "Connect explicitly, discover a fixed tool catalog, and return a service handle.
  Capability changes require an explicit restart. No sampling or roots are granted."
  [config {:keys [credential notify! context unit]
           :or {credential #(System/getenv %) context {}}}]
  (let [changed? (atom false)
        unit (or unit (str "cordure-service-" (files/sha256 (str (UUID/randomUUID))) ".service"))
        connection (if (= "stdio" (:transport config))
                     (stdio! config credential changed? notify! unit)
                     (http! config credential changed? notify!))
        request! (:request! connection)]
    (try
      (let [initialized (request! "initialize" {:protocolVersion protocol-version :capabilities {}
                                               :clientInfo {:name "cordure-harness" :version "1"}} context)]
        (when-not (and (= protocol-version (:protocolVersion initialized))
                       (map? (get-in initialized [:capabilities :tools]))
                       (map? (:serverInfo initialized))
                       (every? #(and (string? %) (<= 1 (count %) 256))
                               ((juxt :name :version) (:serverInfo initialized))))
          (fail! :mcp/negotiation))
        ((:notify! connection) "notifications/initialized" {})
        (let [tools
              (loop [cursor nil seen #{} tools []]
                (when (>= (count seen) 16) (fail! :mcp/catalog-size))
                (let [page (request! "tools/list" (cond-> {} cursor (assoc :cursor cursor)) context)
                      entries (:tools page) next-cursor (:nextCursor page)]
                  (when-not (and (vector? entries) (<= (+ (count tools) (count entries)) 256)
                                 (or (nil? next-cursor) (and (string? next-cursor) (<= 1 (count next-cursor) 8192)
                                                           (not (contains? seen next-cursor)))))
                    (fail! :mcp/catalog))
                  (doseq [tool entries]
                    (when-not (and (map? tool) (string? (:name tool)) (<= 1 (count (:name tool)) 128)
                                   (map? (:inputSchema tool)) (= "object" (get-in tool [:inputSchema :type]))
                                   (or (nil? (:description tool)) (and (string? (:description tool)) (<= (count (:description tool)) 8192))))
                      (fail! :mcp/catalog)))
                  (if next-cursor (recur next-cursor (conj seen next-cursor) (into tools entries))
                      (into tools entries))))]
          (when-not (= (count tools) (count (distinct (map :name tools)))) (fail! :mcp/catalog))
          {:info {:protocol-version protocol-version :server-info (select-keys (:serverInfo initialized) [:name :version])}
           :tools (mapv #(select-keys % [:name :description :inputSchema :outputSchema :annotations]) tools)
           :alive? (:alive? connection) :close! (:close! connection)
           :invoke! (fn [tool arguments ctx]
                      (when @changed? (fail! :mcp/catalog-changed))
                      (let [result (request! "tools/call" {:name tool :arguments arguments} ctx)]
                        (when-not (and (map? result) (vector? (:content result))
                                       (or (not (contains? result :isError)) (boolean? (:isError result))))
                          (fail! :mcp/result))
                        result))}))
      (catch Throwable e ((:close! connection)) (throw e)))))
