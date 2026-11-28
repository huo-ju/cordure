(ns ca.jhuo.harness.mcp.http
  "Streamable HTTP sessions with bounded JSON/SSE responses and cancellation."
  (:require [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.jsonrpc :as wire]
            [ca.jhuo.harness.mcp.transport :as transport]
            [ca.jhuo.harness.schema :as schema]
            [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.io InputStream ByteArrayOutputStream]
           [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets CodingErrorAction]
           [java.time Duration]
           [java.util UUID]
           [java.util.concurrent Callable Future FutureTask TimeUnit TimeoutException ExecutionException]))

(defn- await! [^Future pending ctx]
  (loop []
    (driver/check-context! ctx)
    (let [value (try [:value (.get pending 10 TimeUnit/MILLISECONDS)]
                     (catch TimeoutException _ [:waiting])
                     (catch ExecutionException e (throw (.getCause e))))]
      (if (= :value (first value)) (second value) (recur)))))

(defn- read-bytes! [^InputStream in limit]
  (with-open [out (ByteArrayOutputStream.)]
    (let [buffer (byte-array 8192)]
      (loop [total 0]
        (let [n (.read in buffer)]
          (when (pos? n)
            (when (> (+ total n) limit) (transport/fail! :mcp/response-size))
            (.write out buffer 0 n)
            (recur (+ total n))))))
    (.toByteArray out)))

(defn- utf8! [bytes]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))]
    (str (.decode decoder (ByteBuffer/wrap bytes)))))

(defn open! [config credential changed? notify!]
  (let [client (-> (HttpClient/newBuilder) (.followRedirects HttpClient$Redirect/NEVER)
                   (.connectTimeout (Duration/ofMillis (:timeout-ms config))) (.build))
        session (atom nil) initialized? (atom false) closed? (atom false)
        auth (:credential config)
        secret (when auth (transport/secret! credential (:env auth)))
        _ (when (and auth (not (transport/safe-header? (str (:prefix auth) secret)))) (transport/fail! :mcp/credential-unavailable))
        secrets (if secret [secret] [])
        active (atom #{})
        request
        (fn [method value timeout]
          (when @closed? (transport/fail! :mcp/disconnected))
          (let [builder (-> (HttpRequest/newBuilder (URI. (:url config)))
                            (.timeout (Duration/ofMillis timeout))
                            (.header "Accept" "application/json, text/event-stream")
                            (.header "Content-Type" "application/json")
                            (.method method (if value (HttpRequest$BodyPublishers/ofString (json/write-str (schema/json-value value)))
                                                (HttpRequest$BodyPublishers/noBody))))]
            (when @initialized? (.header builder "MCP-Protocol-Version" transport/protocol-version))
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
          (when-not (and (map? message) (= "2.0" (:jsonrpc message))) (transport/fail! :mcp/protocol))
          (if (:method message)
            (do
              (if (contains? message :id)
                (post-notice! (if (= "ping" (:method message)) (wire/response (:id message) {})
                                 (wire/error-response (:id message) -32601 "Client capability is unavailable")))
                (transport/notice! changed? message notify!))
              nil)
            (when (= id (:id message)) {:value (transport/response! message id)})))
        parse-response!
        (fn [response id]
          (let [status (.statusCode response)
                content-type (str/lower-case (or (.orElse (.firstValue (.headers response) "content-type") nil) ""))]
            (when-not (= 200 status)
              (.close ^InputStream (.body response))
              (transport/fail! (if (= 404 status) :mcp/session-expired :mcp/http-status) {:status status}))
            (when-let [sid (.orElse (.firstValue (.headers response) "mcp-session-id") nil)]
              (when-not (and (<= 1 (count sid) 256) (re-matches #"[\x21-\x7e]+" sid)
                             (or (nil? @session) (= sid @session))) (transport/fail! :mcp/session-id))
              (reset! session sid))
            (with-open [in ^InputStream (.body response)]
              (cond
                (str/starts-with? content-type "application/json")
                (transport/response! (transport/redact (schema/read-json (utf8! (read-bytes! in (:response-bytes config)))) secrets) id)
                (str/starts-with? content-type "text/event-stream")
                ;; Bound each line, each event and the entire response stream. Read
                ;; bytewise so an unterminated line cannot allocate unbounded memory.
                (let [line (ByteArrayOutputStream.)]
                  (loop [total 0 data [] size 0]
                    (when (> total (* 8 (:response-bytes config))) (transport/fail! :mcp/response-size))
                    (let [b (.read in)]
                      (when (= -1 b) (transport/fail! :mcp/disconnected))
                      (if (= 10 b)
                        (let [text (str/replace (utf8! (.toByteArray line)) #"\r$" "")
                              _ (.reset line)]
                          (cond
                            (empty? text)
                            (if (seq data)
                              (if-let [result (receive! (transport/redact (schema/read-json (str/join "\n" data)) secrets) id)]
                                (:value result)
                                (recur (inc total) [] 0))
                              (recur (inc total) [] 0))
                            (str/starts-with? text "data:")
                            (let [part (str/replace (subs text 5) #"^ " "") after (+ size (count part))]
                              (when (> after (:response-bytes config)) (transport/fail! :mcp/response-size))
                              (recur (inc total) (conj data part) after))
                            :else (recur (inc total) data size)))
                        (do
                          (when (>= (.size line) (:response-bytes config)) (transport/fail! :mcp/response-size))
                          (.write line b)
                          (recur (inc total) data size))))))
                :else (transport/fail! :mcp/content-type)))))]
    {:alive? #(not @closed?)
     :notify! (fn [method params]
                (when (= method "notifications/initialized") (reset! initialized? true))
                (let [status (post-notice! (wire/notification method params))]
                  (when (and (= method "notifications/initialized") (not= 202 status))
                    (transport/fail! :mcp/initialization))))
     :request!
     (fn [method params supplied]
       (let [id (str (UUID/randomUUID)) ctx (transport/context config supplied)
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
               (transport/daemon "mcp-http-response" task)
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

