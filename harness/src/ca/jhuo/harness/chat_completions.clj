(ns ca.jhuo.harness.chat-completions
  "Shared Chat Completions wire translation and cancellable HTTP transport."
  (:require [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.events :as events]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.streaming :as streaming]
            [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Version HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers HttpTimeoutException]
           [java.time Duration]
           [java.util.concurrent Callable Future FutureTask TimeUnit TimeoutException ExecutionException]))

(defn- wire-message [message]
  (let [role (name (:role message))]
    (if (= "tool" role)
      {:role role :tool_call_id (:call/id message)
       :content (json/write-str (schema/json-value (:content message)))}
      (cond-> {:role role :content (:content message)}
        (:tool-calls message)
        (assoc :tool_calls
               (mapv (fn [call]
                       {:id (:call/id call) :type "function"
                        :function {:name (:tool call)
                                   :arguments (json/write-str (schema/json-value (:arguments call)))}})
                     (:tool-calls message)))
        (:reasoning-content message) (assoc :reasoning_content (:reasoning-content message))
        (:reasoning message) (assoc :reasoning (:reasoning message))))))

(defn prepare-request [{:keys [command model]}]
  {:url (str (str/replace (:base-url model) #"/+$" "") "/chat/completions")
   :body (cond-> {:model (:remote-model model) :stream (boolean (:stream model))
                  :messages (into [{:role "system" :content (:system command)}]
                                  (map wire-message (:messages command)))}
           (:stream model) (assoc :stream_options {:include_usage true})
           (:max-tokens model) (assoc :max_tokens (:max-tokens model))
           (:thinking model) (assoc :thinking {:type (:thinking model)})
           (:reasoning-effort model) (assoc :reasoning_effort (:reasoning-effort model))
           (seq (:tools command))
           (assoc :tools
                  (mapv (fn [[tool descriptor]]
                          {:type "function"
                           :function {:name tool :description (or (:description descriptor) tool)
                                      :parameters (schema/json-value (or (:input-schema descriptor)
                                                                         {:type "object"}))}})
                        (sort-by key (:tools command)))))})

(defn decode-response [body]
  (let [parsed (schema/read-json body)
        choice (first (:choices parsed))
        message (:message choice)
        response
        (case (:finish_reason choice)
      "stop" (if (string? (:content message)) {:type :final :content (:content message)}
                 (throw (ex-info "Missing assistant content" {:error/type :model/invalid-response})))
      "tool_calls"
      {:type :tool-calls :content (or (:content message) "")
       :reasoning-content (:reasoning_content message)
       :reasoning (:reasoning message)
       :calls (mapv (fn [call]
                      {:tool (get-in call [:function :name]) :call/id (:id call)
                       ;; Malformed arguments reach the normal tool schema gate
                       ;; and return a tool error which the model can correct.
                       :arguments (try (schema/read-json (get-in call [:function :arguments]))
                                       (catch Exception _ (get-in call [:function :arguments])))})
                    (:tool_calls message))}
      (throw (ex-info "Provider did not complete the response"
                      {:error/type :model/incomplete :reason (:finish_reason choice)
                       :provider/metadata (select-keys parsed [:id :model :created :usage])})))]
    (assoc response :provider/metadata (select-keys parsed [:id :model :created :usage]))))

(defn- await! [^Future future context end-ms]
  (try
    (loop []
      (driver/check-context! context)
      (when (and end-ms (>= (System/currentTimeMillis) end-ms))
        (throw (ex-info "Model request timed out" {:error/type :model/timeout})))
      (let [value (try [:done (.get future 20 TimeUnit/MILLISECONDS)]
                       (catch TimeoutException _ [:waiting]))]
        (if (= :done (first value)) (second value) (recur))))
    (catch ExecutionException e
      (if (instance? HttpTimeoutException (.getCause e))
        (throw (ex-info "Model request timed out" {:error/type :model/timeout}))
        (throw (.getCause e))))
    (finally (when-not (.isDone future) (.cancel future true)))))

(defn http-error
  "Classify only explicit context errors. Generic 400/413 responses are not a
  reason to spend more model requests. Provider messages are not persisted."
  [status body]
  (let [error (try (:error (schema/read-json body)) (catch Exception _ nil))
        code (:code error)
        message (when (string? (:message error)) (str/lower-case (:message error)))
        overflow? (and (#{400 413} status)
                       (or (#{"context_length_exceeded" "context_window_exceeded"} code)
                           (and message
                                (or (re-find #"maximum context length.{0,160}(exceed|requested|request has|input has)" message)
                                    (re-find #"(exceed.{0,80}context (length|window)|context (length|window).{0,80}exceed)" message)))))]
    {:error/type (cond overflow? :model/context-overflow
                       (= 401 status) :model/auth
                       (= 429 status) :model/rate-limit
                       :else :model/http)
     :status status}))

(defn adapter
  "Create the effect adapter. credential is a function to keep secrets out of
  descriptors and recorded requests. No automatic request replay or retry."
  [{:keys [credential credential-required? allow-http? http-hosts]
    :or {credential (constantly nil) credential-required? true}}]
  ;; Java's automatic h2c upgrade can make HTTP/1.1 model servers lose the POST
  ;; body. Chat Completions works over HTTP/1.1 without protocol negotiation.
  (let [client (-> (HttpClient/newBuilder) (.version HttpClient$Version/HTTP_1_1)
                   (.connectTimeout (Duration/ofSeconds 10)) .build)]
    (fn [{:keys [command context]}]
      (let [started (System/nanoTime)
            {:keys [url body]} (:provider/request command)
            uri (URI/create url)
            _ (when-not (or (= "https" (.getScheme uri))
                             (and allow-http? (= "http" (.getScheme uri))
                                  (or (nil? http-hosts) (http-hosts (.getHost uri)))))
                (throw (ex-info "Provider URL must use HTTPS" {:error/type :model/url})))
            _ (when (or (.getUserInfo uri) (.getFragment uri) (.getQuery uri))
                (throw (ex-info "Invalid provider URL" {:error/type :model/url})))
            secret (credential)
            _ (when (and credential-required? (str/blank? secret))
                (throw (ex-info "Missing provider credential" {:error/type :model/missing-credential})))
            timeout-ms (get-in context [:limits :model-timeout-ms] 60000)
            ends (keep identity [(when timeout-ms (+ (System/currentTimeMillis) timeout-ms))
                                 (:deadline-ms context)])
            end-ms (when (seq ends) (apply min ends))
            builder (cond-> (HttpRequest/newBuilder uri)
                      end-ms (.timeout (Duration/ofMillis (max 1 (- end-ms (System/currentTimeMillis)))))
                      (not (str/blank? secret)) (.header "Authorization" (str "Bearer " secret)))
            request (-> builder (.header "Content-Type" "application/json")
                        (.POST (HttpRequest$BodyPublishers/ofString (json/write-str body))) .build)
            response (await! (.sendAsync client request (HttpResponse$BodyHandlers/ofInputStream))
                             context end-ms)]
        (with-open [stream (.body response)]
          (when-not (= 200 (.statusCode response))
            (let [read-error (FutureTask. ^Callable
                                         #(String. ^bytes (.readNBytes stream 8192)
                                                   java.nio.charset.StandardCharsets/UTF_8))]
              (doto (Thread. read-error) (.setDaemon true) (.start))
              (throw (ex-info "Provider HTTP failure"
                              (http-error (.statusCode response) (await! read-error context end-ms))))))
          (let [limit (get-in context [:limits :model-output-bytes] 8388608)
                delta-index (volatile! 0)
                delta! (fn [delta]
                         (events/notify! (:on-event context)
                                         {:event/type :model/delta :durable? false :request/id (:request/id command)
                                          :purpose (:purpose command) :delta/index (vswap! delta-index inc)
                                          :delta delta}))
                read-task (FutureTask.
                           ^Callable
                           (fn []
                             (if (:stream body)
                               (json/write-str (streaming/read-response!
                                                stream {:wire-bytes (get-in context [:limits :model-stream-bytes] 67108864)
                                                        :output-bytes limit}
                                                (get-in context [:limits :max-tool-calls-per-step] 8) delta!))
                               (let [bytes (.readNBytes stream (int (inc limit)))]
                                 (when (> (alength ^bytes bytes) limit)
                                   (throw (ex-info "Provider response is too large" {:error/type :model/output-limit})))
                                 (String. ^bytes bytes java.nio.charset.StandardCharsets/UTF_8)))))
                _ (doto (Thread. read-task) (.setDaemon true) (.start))
                text (await! read-task context end-ms)]
            (assoc-in (decode-response text)
                      [:provider/metadata :elapsed-ms]
                      (long (/ (- (System/nanoTime) started) 1000000)))))))))
