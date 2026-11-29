(ns ca.jhuo.harness.rpc
  "A long-lived stdio JSON-RPC host with durable asynchronous operation receipts."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jsonrpc :as wire]
            [ca.jhuo.harness.jobs :as jobs]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.operations :as operations]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.session-records :as records]
            [ca.jhuo.harness.store :as store])
  (:import [java.io BufferedInputStream InputStream OutputStream PrintStream IOException]
           [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(def supported-methods
  ["system.info" "system.shutdown" "runtime.inspect"
   "session.list" "session.get" "session.events" "session.transcript" "session.message" "session.pending" "session.update"
   "session.export" "session.import" "session.fork" "session.run" "session.resume"
   "session.enqueue" "session.cancel" "operation.get" "operation.list"
   "tool.invoke" "platform.info" "job.get" "job.list" "job.output" "job.artifact" "job.output-content" "job.artifact-content" "job.cancel"])

(defn- params! [params required optional]
  (when-not (and (map? params) (every? #(contains? params %) required)
                 (every? (set (concat required optional)) (keys params)))
    (throw (wire/rpc-error -32602 "Invalid params")))
  params)

(defn- writable! [{:keys [host closing?]}]
  (when (or (nil? host) @closing?)
    (throw (wire/rpc-error -32001 "Execution is unavailable" {:code (if host :rpc/closing :rpc/records-mode)}))))

(defn- info [{:keys [store host]}]
  {:api-version 1 :transport "stdio-jsonrpc-2.0" :mode (if host "execute" "records")
   :store/id (store/id store)
   :methods supported-methods :max-frame-bytes wire/max-frame-bytes :max-batch-size 64
   :active-installation (select-keys (store/active-installation store) [:revision :bundle-id :host-build-id :worker-runtime-id])
   :operation-recovery "Interrupted receipts require an explicit session.resume; reopening never runs work."
   :migration "A new session receives closed conversation history; archived execution identities remain unchanged."})

(defn dispatch!
  "Named parameters only. This surface is for the trusted owner of the stdio pipe."
  [{:keys [store host controller closing?] :as server} request]
  (let [p (get request :params {}) request-id (:id request)]
    (case (:method request)
      "system.info" (do (params! p [] []) (info server))
      "system.shutdown" (do (params! p [] []) (reset! closing? true) {:status :closing})
      "tool.invoke"
      (do (params! p [:session :tool :arguments] [:operation-id :options]) (writable! server)
          (operations/submit! controller :invoke (:session p) (select-keys p [:tool :arguments])
                              (get p :options {}) (:operation-id p) request-id))
      "platform.info" (do (params! p [] []) (writable! server) (platform/info (:platform host)))
      ("job.get" "job.list" "job.output" "job.artifact" "job.output-content" "job.artifact-content" "job.cancel")
      (do
        (when (= "job.cancel" (:method request))
          (writable! server)
          (when-not (get-in host [:platform :jobs]) (throw (wire/rpc-error -32001 "Platform is not configured"))))
        (let [runtime (or (get-in host [:platform :jobs])
                          {:store store :root (.resolve (:root store) "background-jobs")})]
          (case (:method request)
            "job.get" (do (params! p [:job-id] []) (jobs/get-job runtime (:job-id p) nil))
            "job.list" (do (params! p [] [:session :after :limit])
                           (jobs/list-jobs runtime (:session p) (get p :after 0) (get p :limit 100)))
            "job.output" (do (params! p [:job-id] [:stream :offset :limit :attempt])
                             (jobs/output! runtime (:job-id p) nil (get p :stream "stdout") (get p :offset 1) (get p :limit 200) (:attempt p)))
            "job.artifact" (do (params! p [:job-id :path] [:offset :limit :attempt])
                               (jobs/artifact! runtime (:job-id p) nil (:path p) (get p :offset 1) (get p :limit 200) (:attempt p)))
            "job.output-content" (do (params! p [:job-id] [:stream :offset :limit :attempt :sha256])
                                      (jobs/output-content! runtime (:job-id p) nil (get p :stream "stdout") (get p :offset 0) (get p :limit 8192) (:attempt p) (:sha256 p)))
            "job.artifact-content" (do (params! p [:job-id :path] [:offset :limit :attempt :sha256])
                                        (jobs/artifact-content! runtime (:job-id p) nil (:path p) (get p :offset 0) (get p :limit 8192) (:attempt p) (:sha256 p)))
            "job.cancel" (do (params! p [:job-id] []) (jobs/cancel! runtime (:job-id p) nil)))))
      "runtime.inspect"
      (do (params! p [] [:section :kind :detail :tool-name :tool-names]) (writable! server)
          (let [bundle (manager/capture! host) arguments (merge {:section "runtime"} p)]
            (schema/validate! (get-in bundle [:runtime :root :harness/tools "runtime_inspect" :input-schema]) arguments)
            (manager/inspect host bundle (:section arguments) (:tool-name p)
                             (select-keys p [:kind :detail :tool-names]))))
      "session.list"
      (do (params! p [] [:after :limit :include-archived]) (records/list-sessions store p))
      "session.get"
      (do (params! p [:session] [:include-messages])
          (records/session store (:session p) (get p :include-messages false)))
      "session.events"
      (do (params! p [:session] [:after :limit])
          (records/events-page store (:session p) (get p :after 0) (get p :limit 100)))
      "session.transcript"
      (do (params! p [:session] [:before :limit])
          (records/transcript store (:session p) (:before p) (get p :limit 40)))
      "session.message"
      (do (params! p [:session :index] [:part :offset :limit :sha256])
          (records/message-content store (:session p) (:index p) (get p :part "content") (get p :offset 0) (get p :limit 8192) (:sha256 p)))
      "session.pending"
      (do (params! p [:session] []) (:inbox (records/session store (:session p) false)))
      "session.update"
      (do (params! p [:session] [:title :archived]) (writable! server)
          (records/metadata! store (:session p) (select-keys p [:title :archived])))
      "session.export"
      (do (params! p [:session] [:path])
          (if (contains? p :path)
            (do (when-not (string? (:path p)) (throw (wire/rpc-error -32602 "Invalid path")))
                (records/export-file! store (:session p) (:path p)))
            (records/export-session store (:session p))))
      "session.import"
      (do (params! p [:session] [:archive :path :through]) (writable! server)
          (when (= (contains? p :archive) (contains? p :path))
            (throw (wire/rpc-error -32602 "Provide exactly one of archive or path")))
          (when (and (contains? p :path) (not (string? (:path p))))
            (throw (wire/rpc-error -32602 "Invalid path")))
          (records/import-session! store (:session p)
                                   (if (contains? p :archive) (:archive p) (records/read-archive-file (:path p)))
                                   (:through p)))
      "session.fork"
      (do (params! p [:source :target] [:through]) (writable! server)
          (when (and (contains? p :through) (not (pos-int? (:through p))))
            (throw (wire/rpc-error -32602 "Invalid boundary")))
          (app/fork! host (:source p) (:target p) (:through p)))
      "session.run"
      (do (params! p [:session :content] [:operation-id :options]) (writable! server)
          (operations/submit! controller :run (:session p) (:content p) (get p :options {})
                              (:operation-id p) request-id))
      "session.resume"
      (do (params! p [:session] [:operation-id :options]) (writable! server)
          (operations/submit! controller :resume (:session p) nil (get p :options {})
                              (:operation-id p) request-id))
      "session.enqueue"
      (do (params! p [:session :content] [:input-id :mode :options]) (writable! server)
          (when-not (#{"steer" "follow-up"} (get p :mode "steer"))
            (throw (wire/rpc-error -32602 "Invalid input mode")))
          (operations/enqueue! controller (:session p) (:content p)
                               (cond-> (assoc (operations/options! (get p :options {}))
                                               :mode (keyword (get p :mode "steer")))
                                 (:input-id p) (assoc :input-id (:input-id p))) request-id))
      "session.cancel"
      (do (params! p [:session] []) (writable! server) (operations/cancel! controller (:session p)))
      "operation.get"
      (do (params! p [:operation-id] [])
          (if-let [operation (operations/get-operation store (:operation-id p))]
            (operations/public-receipt operation)
            (throw (wire/rpc-error -32004 "Operation not found"))))
      "operation.list"
      (do (params! p [] [:session :limit])
          (mapv operations/public-receipt (operations/list-operations store (:session p) (get p :limit 50))))
      (throw (wire/rpc-error -32601 "Method not found")))))

(defn- handle-one [server value]
  (try
    (let [request (wire/request! value)
          reply? (contains? request :id)]
      (try
        (let [result (dispatch! server request)]
          (when reply? (wire/response (:id request) result)))
        (catch Exception e (when reply? (wire/exception-response (:id request) e)))))
    (catch Exception e
      (wire/exception-response (when (and (map? value) (or (nil? (:id value))
                                                          (string? (:id value)) (number? (:id value)))) (:id value)) e))))

(defn- handle-message [server value]
  (if (vector? value)
    (if (<= 1 (count value) 64)
      (let [responses (vec (keep #(handle-one server %) value))]
        (when (seq responses) responses))
      (wire/error-response nil -32600 "A batch must contain 1 to 64 requests"))
    (handle-one server value)))

(defn- start-thread! [name f]
  (doto (Thread. ^Runnable f name) (.setDaemon true) (.start)))

(defn serve!
  "Serve one multiplexed connection. EOF, broken output and overflow cancel work.
  The caller owns the store and closes it only after this function returns."
  [{:keys [host store input output operation-options]
    :or {input System/in output System/out operation-options {}}}]
  (let [store (or store (:store host))
        _ (when-not store (throw (wire/rpc-error -32603 "Store is required")))
        closing? (atom false) broken? (atom false) output-done? (atom false)
        incoming (ArrayBlockingQueue. 32) outgoing (ArrayBlockingQueue. 1024)
        break! (fn [] (reset! broken? true) (reset! closing? true))
        send! (fn [value]
                (when-not @broken?
                  (let [frame (wire/encode-frame value)]
                    (when-not (.offer outgoing frame)
                      (break!)
                      (throw (wire/rpc-error -32005 "Output consumer is too slow"))))))
        controller (when host
                     (operations/open! host
                                       (assoc operation-options :on-event
                                              (fn [event]
                                                (try (send! (wire/notification "harness.event" event))
                                                     (catch Exception _ (break!)))))))
        server {:host host :store store :controller controller :closing? closing?}
        writer (start-thread!
                "harness-rpc-output"
                (fn []
                  (try
                    (loop []
                      (when-not @broken?
                        (if-let [frame (.poll outgoing 100 TimeUnit/MILLISECONDS)]
                          (do (.write ^OutputStream output ^bytes frame) (.flush ^OutputStream output)
                              ;; System.out reports broken pipes through checkError.
                              (when (and (instance? PrintStream output) (.checkError ^PrintStream output))
                                (throw (IOException. "RPC output disconnected")))
                              (recur))
                          (when-not @output-done? (recur)))))
                    (catch Exception _ (break!)))))
        reader (start-thread!
                "harness-rpc-input"
                (fn []
                  (try
                    (let [stream (BufferedInputStream. ^InputStream input)]
                      (loop []
                        (when-not @closing?
                          (let [frame (or (wire/read-frame! stream wire/max-frame-bytes) ::eof)]
                            (loop []
                              (when (and (not @closing?) (not (.offer incoming frame 100 TimeUnit/MILLISECONDS)))
                                (recur)))
                            (when-not (= ::eof frame) (recur))))))
                    (catch Exception _ (reset! closing? true)))))]
    (try
      (send! (wire/notification "harness.ready" (info server)))
      (loop []
        (when-not @closing?
          (when-let [frame (.poll incoming 100 TimeUnit/MILLISECONDS)]
            (if (= ::eof frame)
              (reset! closing? true)
              (when-let [response (if-let [error (:error frame)]
                                    (wire/exception-response nil error)
                                    (handle-message server (:value frame)))]
                (try (send! response)
                     (catch Exception e
                       (when-not @broken?
                         (send! (wire/exception-response (when (map? response) (:id response)) e))))))))
          (recur)))
      {:status :closed :output-broken? @broken?}
      (finally
        (reset! closing? true)
        (when controller (operations/close! controller))
        (reset! output-done? true)
        ;; The output thread is a daemon: an unread pipe must not keep the store
        ;; locked after all accepted work has reached a durable settlement.
        (.join writer 1000)
        (try (.close ^InputStream input) (catch Exception _ nil))
        (.interrupt reader)))))

(defn -main [& [configuration mode & tail]]
  (try
    (when-not (and configuration (empty? tail) (contains? #{nil "execute" "records"} mode))
      (throw (wire/rpc-error -32602 "Usage: ca.jhuo.harness.rpc CONFIG [execute|records]")))
    (binding [*out* *err*]
      (let [config (files/decode (files/read-bounded configuration 65536))]
        (if (= "records" mode)
          (with-open [s (store/open-records! (:directory config))]
            (serve! {:store s}))
          (let [host (app/open! config)]
            (try
              (serve! {:host host :operation-options {:default-options (select-keys config [:limits :required-capabilities])}})
              (finally (app/close! host)))))))
    (catch Exception e
      (binding [*out* *err*] (prn {:status :failed :error (or (:error/type (ex-data e)) :rpc/startup)}))
      (System/exit 1))))
