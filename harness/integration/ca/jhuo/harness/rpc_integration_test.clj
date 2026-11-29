(ns ca.jhuo.harness.rpc-integration-test
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jsonrpc :as wire]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.io BufferedInputStream OutputStream]
           [java.util.concurrent TimeUnit]))

(defn- await-message
  ([client pred] (await-message client 0 pred))
  ([client offset pred]
   (let [deadline (+ (System/nanoTime) 30000000000)]
     (loop []
       (if-let [value (first (filter pred (drop offset @(:messages client))))]
         value
         (if (< (System/nanoTime) deadline)
           (do (Thread/sleep 10) (recur))
           (throw (ex-info "RPC fixture did not produce the expected message"
                           {:messages (take-last 5 @(:messages client)) :stderr @(:stderr client)
                            :wire-errors @(:wire-errors client)}))))))))

(defn- start! [root mode workers]
  (let [argv [(str (System/getProperty "java.home") "/bin/java") "--enable-native-access=ALL-UNNAMED"
              "-cp" (System/getProperty "java.class.path") "clojure.main" "-m" "ca.jhuo.harness.rpc-fixture"
              (str root) mode (str workers)]
        process (.start (ProcessBuilder. ^java.util.List argv))
        messages (atom []) errors (atom []) stderr (atom "") stop-reading? (atom false) reader-closed (promise)
        client {:process process :input (.getOutputStream process) :output (.getInputStream process)
                :messages messages :wire-errors errors :stderr stderr :next-id (atom 0)
                :stop-reading? stop-reading? :reader-closed reader-closed}]
    (doto (Thread.
           ^Runnable
           (fn []
             (try
               (with-open [in (BufferedInputStream. (.getInputStream process))]
                 (loop []
                   (when-not @stop-reading?
                     (when-let [frame (wire/read-frame! in wire/max-frame-bytes)]
                       (if-let [error (:error frame)] (swap! errors conj (ex-message error))
                           (swap! messages conj (:value frame)))
                       (recur)))))
               (catch Exception _ nil)
               (finally (deliver reader-closed true)))) "rpc-test-reader")
      (.setDaemon true) (.start))
    (doto (Thread. ^Runnable
                   (fn []
                     (try
                       (with-open [reader (io/reader (.getErrorStream process))]
                         (doseq [line (line-seq reader)]
                           (swap! stderr #(subs (str % line "\n") 0 (min 131072 (count (str % line "\n")))))))
                       (catch Exception _ nil))) "rpc-test-stderr")
      (.setDaemon true) (.start))
    (try
      (await-message client #(= "harness.ready" (:method %)))
      client
      (catch Throwable e (.destroyForcibly process) (throw e)))))

(defn- send! [client value]
  (.write ^OutputStream (:input client) ^bytes (wire/encode-frame value))
  (.flush ^OutputStream (:input client)))

(defn- call! [client method params]
  (let [id (swap! (:next-id client) inc)]
    (send! client {:jsonrpc "2.0" :id id :method method :params params})
    (await-message client #(and (map? %) (= id (:id %))))))

(defn- settled! [client operation-id]
  (-> (await-message client #(and (= "harness.event" (:method %))
                                  (= operation-id (get-in % [:params :event :operation :operation/id]))))
      (get-in [:params :event :operation])))

(defn- model-started! [client operation-id]
  (await-message client #(and (= "harness.event" (:method %))
                              (= operation-id (get-in % [:params :operation/id]))
                              (= "model/requested" (get-in % [:params :event :event/type])))))

(defn- stop! [client]
  (let [process ^Process (:process client)]
    (when (.isAlive process)
      (try (send! client {:jsonrpc "2.0" :id "stop" :method "system.shutdown"}) (catch Exception _ nil))
      (try (.close ^OutputStream (:input client)) (catch Exception _ nil))
      (when-not (.waitFor process 30 TimeUnit/SECONDS)
        (.destroyForcibly process) (.waitFor process 5 TimeUnit/SECONDS)))))

(defn- calls [root]
  (let [file (io/file (str root) "model-calls.edn")]
    (if (.isFile file) (mapv files/decode (str/split-lines (slurp file))) [])))

(deftest subprocess-controls-and-other-sessions-remain-responsive-during-a-model-call
  (let [root (temp-dir) client (start! root "execute" 2)]
    (try
      (let [response (call! client "session.run" {:session "slow" :content "wait" :operation-id "slow-op"})]
        (is (= "queued" (get-in response [:result :status])))
        (model-started! client "slow-op")
        (is (= "awaiting-model" (get-in (call! client "session.get" {:session "slow"}) [:result :phase])))
        (is (= "queued" (get-in (call! client "session.enqueue" {:session "slow" :content "corrected" :input-id "steer"}) [:result :status])))
        (call! client "session.enqueue" {:session "slow" :content "after" :input-id "next" :mode "follow-up"})
        (is (= ["steer" "next"] (mapv :input/id (:result (call! client "session.pending" {:session "slow"})))))
        (call! client "session.run" {:session "fast" :content "quick" :operation-id "fast-op"})
        (is (= "echo: quick" (get-in (settled! client "fast-op") [:result :reply])))
        (is (= "running" (get-in (call! client "operation.get" {:operation-id "slow-op"}) [:result :status])))
        (spit (str (.resolve root "release")) "release")
        (let [result (settled! client "slow-op")
              facts (get-in (call! client "session.events" {:session "slow"}) [:result :events])
              claims (filter #(= "input/claimed" (:event/type %)) facts)
              boundary (:event/seq (first (filter #(= "turn/end" (:event/type %)) facts)))
              events (filter #(and (= "harness.event" (:method %)) (= "slow-op" (get-in % [:params :operation/id]))) @(:messages client))]
          (is (= "echo: after" (get-in result [:result :reply])))
          (is (= ["steer" "task"] (mapv :delivery claims)))
          (is (= ["steer" "next"] (mapv :input/id claims)))
          (is (every? #(= "slow" (get-in % [:params :session/id])) events))
          (is (every? #(= (:id response) (get-in % [:params :rpc/request-id])) events))
          (is (some #(= "model/delta" (get-in % [:params :event :event/type])) events))
          (call! client "session.fork" {:source "slow" :target "branch" :through boundary})
          (is (= "echo: corrected" (-> (call! client "session.get" {:session "branch" :include-messages true})
                                        (get-in [:result :messages]) last :content)))
          (is (empty? (:result (call! client "session.pending" {:session "branch"})))))
        (let [before (count (calls root))
              repeat (call! client "session.run" {:session "slow" :content "wait" :operation-id "slow-op"})]
          (is (true? (get-in repeat [:result :replayed?])))
          (is (= before (count (calls root))))
          (is (= "operation/id-conflict"
                 (get-in (call! client "session.run" {:session "slow" :content "different" :operation-id "slow-op"})
                         [:error :data :code])))))
      (is (empty? @(:wire-errors client)))
      (finally (stop! client)))))

(defn- eventually-value [f]
  (let [end (+ (System/currentTimeMillis) 30000)]
    (loop []
      (if-let [value (f)] value
          (if (> (System/currentTimeMillis) end) (throw (ex-info "Platform fixture did not settle" {}))
              (do (Thread/sleep 10) (recur)))))))

(defn- operator! [client session tool args operation-id]
  (let [response (call! client "tool.invoke" {:session session :tool tool :arguments args :operation-id operation-id})]
    (when (:error response) (throw (ex-info "Operator call rejected" response)))
    (get-in (settled! client (get-in response [:result :operation/id])) [:result :result])))

(defn- mcp-calls [root]
  (let [path (io/file (str root) "mcp/requests.jsonl")]
    (if (.isFile path) (into [] (keep #(try (schema/read-json %) (catch Exception _ nil))) (str/split-lines (slurp path))) [])))

(defn- kill-client! [client]
  (.destroyForcibly ^Process (:process client))
  (when-not (.waitFor ^Process (:process client) 5 TimeUnit/SECONDS)
    (throw (ex-info "Fixture process did not stop" {}))))

(deftest killed-platform-hosts-do-not-replay-jobs-services-or-child-agents
  (let [root (temp-dir) client (atom (start! root "platform" 2))]
    (try
      (operator! @client "jobs" "job_manager" {:action "start" :profile "crash-writer" :job_id "writer"} "writer-start")
      (eventually-value #(some (fn [line] (= "started" (:text line)))
                                (get-in (call! @client "job.output" {:job-id "writer"}) [:result :lines])))
      (kill-client! @client)
      (reset! client (start! root "platform" 2))
      (is (= "unknown" (get-in (call! @client "job.get" {:job-id "writer"}) [:result :status])))
      (is (= "effect\n" (slurp (io/file (str root) "workspace/effects.txt"))))
      (is (false? (get-in (call! @client "job.output" {:job-id "writer"}) [:result :output-complete])))
      (operator! @client "agent-owner" "agent_start" {:profile "editor" :task "child-wait" :job_id "child-wait"} "child-start")
      (eventually-value #(.isFile (io/file (str root) "child-started")))
      (let [before (calls root)]
        (kill-client! @client)
        (reset! client (start! root "platform" 2))
        (is (= "interrupted" (get-in (call! @client "job.get" {:job-id "child-wait"}) [:result :status])))
        (is (= before (calls root)))
        (spit (io/file (str root) "release-child") "ready")
        (is (= "completed" (:status (operator! @client "agent-owner" "job_manager" {:action "resume" :job_id "child-wait"} "resume-child"))))
        (eventually-value #(= "completed" (get-in (call! @client "job.get" {:job-id "child-wait"}) [:result :status])))
        (let [job (:result (call! @client "job.get" {:job-id "child-wait"}))]
          (is (= 2 (:attempt job)))
          (is (= "child resumed" (get-in job [:result :reply]))))
        (is (= 2 (count (filter #(= "child-wait" (:task %)) (calls root)))))
        (is (false? (get-in (call! @client "job.output" {:job-id "child-wait" :stream "events" :attempt 1}) [:result :output-complete]))))
      (operator! @client "service-owner" "service_manager" {:action "start" :service "mcp"} "crash-service-start")
      (call! @client "tool.invoke" {:session "service-owner" :tool "service_call"
                                    :arguments {:service "mcp" :tool "sleep" :arguments {}} :operation-id "uncertain-service-call"})
      (let [requested (await-message @client #(and (= "harness.event" (:method %))
                                                   (= "uncertain-service-call" (get-in % [:params :operation/id]))
                                                   (= "tool/requested" (get-in % [:params :event :event/type]))))
            receipt-id (get-in requested [:params :event :command :command/id])
            pid (parse-long (str/trim (slurp (io/file (str root) "mcp/pid"))))]
        (eventually-value #(some (fn [call] (= "sleep" (:tool call))) (mcp-calls root)))
        (kill-client! @client)
        (reset! client (start! root "platform" 2))
        (is (= "interrupted" (get-in (call! @client "platform.info" {}) [:result :services 0 :status])))
        (is (eventually-value #(let [process (java.lang.ProcessHandle/of pid)]
                                 (or (.isEmpty process) (not (.isAlive (.get process)))))))
        (call! @client "session.resume" {:session "service-owner" :operation-id "resume-service-owner"})
        (settled! @client "resume-service-owner")
        (is (= "unknown" (:status (operator! @client "service-owner" "service_manager"
                                              {:action "receipt" :receipt_id receipt-id} "read-service-receipt"))))
        (is (= 1 (count (filter #(= "sleep" (:tool %)) (mcp-calls root)))))
        (is (= 1 (count (filter #(= "initialize" (:method %)) (mcp-calls root))))))
      (is (empty? @(:wire-errors @client)))
      (finally (stop! @client)))))

(deftest platform-tools-remain-asynchronous-and-job-records-work-offline
  (let [root (temp-dir) client (start! root "platform" 2)]
    (try
      (is (true? (get-in (call! client "platform.info" {}) [:result :enabled])))
      (is (= "completed" (:status (operator! client "control" "service_manager" {:action "start" :service "mcp"} "start-mcp"))))
      (let [result (operator! client "control" "service_call" {:service "mcp" :tool "echo" :arguments {:value 3}} "echo-mcp")]
        (is (= {:value 3} (get-in result [:result :value :structuredContent]))))
      (call! client "tool.invoke" {:session "slow-service" :tool "service_call"
                                   :arguments {:service "mcp" :tool "sleep" :arguments {}} :operation-id "sleep-mcp"})
      (eventually-value #(some (fn [call] (= "sleep" (:tool call))) (mcp-calls root)))
      (call! client "session.run" {:session "other" :content "parent-live" :operation-id "parallel-parent"})
      (is (= "echo: parent-live" (get-in (settled! client "parallel-parent") [:result :reply])))
      (call! client "session.cancel" {:session "slow-service"})
      (let [cancelled (settled! client "sleep-mcp")]
        (is (= "cancelled" (:status cancelled)))
        (is (= "unknown" (get-in cancelled [:result :result :status])))
        (is (= "task/cancelled" (get-in cancelled [:result :result :reason]))))
      (is (eventually-value #(some (fn [call] (= "notifications/cancelled" (:method call))) (mcp-calls root))))
      (is (true? (get-in (call! client "platform.info" {}) [:result :enabled])))
      (is (= "fast" (:job/id (operator! client "jobs" "job_manager" {:action "start" :profile "fast" :job_id "fast"} "fast-job"))))
      (is (eventually-value #(= "completed" (get-in (call! client "job.get" {:job-id "fast"}) [:result :status]))))
      (is (= ["one" "two"] (mapv :text (get-in (call! client "job.output" {:job-id "fast"}) [:result :lines]))))
      (is (empty? @(:wire-errors client)))
      (finally (stop! client)))
    (let [reader (start! root "records" 2)]
      (try
        (is (= "completed" (get-in (call! reader "job.get" {:job-id "fast"}) [:result :status])))
        (is (= ["fast"] (mapv :job/id (get-in (call! reader "job.list" {}) [:result :jobs]))))
        (is (= ["err"] (mapv :text (get-in (call! reader "job.output" {:job-id "fast" :stream "stderr"}) [:result :lines]))))
        (is (= "err\n" (get-in (call! reader "job.output-content" {:job-id "fast" :stream "stderr"}) [:result :text])))
        (is (= "pare" (get-in (call! reader "session.message" {:session "other" :index 0 :limit 4}) [:result :text])))
        (is (= -32001 (get-in (call! reader "job.cancel" {:job-id "fast"}) [:error :code])))
        (finally (stop! reader))))))

(deftest cancellation-reaches-running-and-queued-operations-and-eof-settles-before-closing
  (let [root (temp-dir) client (start! root "execute" 1)]
    (try
      (call! client "session.run" {:session "active" :content "wait" :operation-id "active-op"})
      (model-started! client "active-op")
      (await-message client #(= "model/delta" (get-in % [:params :event :event/type])))
      (call! client "session.run" {:session "queued" :content "must never execute" :operation-id "queued-op"})
      (call! client "session.enqueue" {:session "active" :content "later" :input-id "later" :mode "follow-up"})
      (is (true? (get-in (call! client "session.cancel" {:session "queued"}) [:result :paused?])))
      (call! client "session.cancel" {:session "active"})
      (is (= "cancelled" (:status (settled! client "active-op"))))
      (is (= "cancelled" (:status (settled! client "queued-op"))))
      (is (= 1 (count (calls root))))
      (is (= ["later"] (mapv :input/id (:result (call! client "session.pending" {:session "active"})))))
      (call! client "session.resume" {:session "active" :operation-id "resume-op"})
      (is (= "echo: later" (get-in (settled! client "resume-op") [:result :reply])))
      (call! client "session.run" {:session "active" :content "wait" :operation-id "eof-op"})
      (model-started! client "eof-op")
      (.close ^OutputStream (:input client))
      (is (.waitFor ^Process (:process client) 30 TimeUnit/SECONDS))
      (is (= 0 (.exitValue ^Process (:process client))))
      (is (= "cancelled" (:status (settled! client "eof-op"))))
      (finally (stop! client)))
    (let [before (count (calls root)) reader (start! root "records" 1)]
      (try
        (is (= "records" (get-in (call! reader "system.info" {}) [:result :mode])))
        (is (true? (get-in (call! reader "session.get" {:session "active"}) [:result :paused?])))
        (is (= "cancelled" (get-in (call! reader "operation.get" {:operation-id "eof-op"}) [:result :status])))
        (is (= -32001 (get-in (call! reader "session.run" {:session "x" :content "no"}) [:error :code])))
        (is (= before (count (calls root))))
        (finally (stop! reader))))))

(deftest killed-process-reopens-with-interrupted-receipts-and-requires-explicit-resume
  (let [root (temp-dir) first-client (start! root "execute" 2)]
    (try
      (call! first-client "session.run" {:session "s" :content "wait" :operation-id "crashed-op"})
      (await-message first-client #(= "model/delta" (get-in % [:params :event :event/type])))
      (call! first-client "session.enqueue" {:session "s" :content "after crash" :input-id "after" :mode "follow-up"})
      (.destroyForcibly ^Process (:process first-client))
      (is (.waitFor ^Process (:process first-client) 10 TimeUnit/SECONDS))
      (finally (stop! first-client)))
    (let [second-client (start! root "execute" 2)]
      (try
        (is (= 1 (count (calls root))))
        (is (= "interrupted" (get-in (call! second-client "operation.get" {:operation-id "crashed-op"}) [:result :status])))
        (let [retry (call! second-client "session.run" {:session "s" :content "wait" :operation-id "crashed-op"})]
          (is (true? (get-in retry [:result :replayed?])))
          (is (= "interrupted" (get-in retry [:result :status]))))
        (is (= 1 (count (calls root))))
        (spit (str (.resolve root "release")) "release")
        (call! second-client "session.resume" {:session "s" :operation-id "recovery"})
        (is (= "echo: after crash" (get-in (settled! second-client "recovery") [:result :reply])))
        (is (= 3 (count (calls root))))
        (let [facts (get-in (call! second-client "session.events" {:session "s"}) [:result :events])
              commands (keep :command (filter #(= "model/requested" (:event/type %)) facts))]
          (is (= [1 2 1] (mapv :attempt commands)))
          (is (= (:command/id (first commands)) (:command/id (second commands))))
          (is (= (:messages (first commands)) (:messages (second commands)))))
        (is (empty? @(:wire-errors second-client)))
        (finally (stop! second-client))))))

(deftest output-disconnection-does-not-leave-the-store-owned-or-commands-unsettled
  (let [root (temp-dir) client (start! root "execute" 2)]
    (try
      (call! client "session.run" {:session "s" :content "wait" :operation-id "disconnect"})
      (await-message client #(= "model/delta" (get-in % [:params :event :event/type])))
      ;; Closing an fd while another thread is in read(2) can leave that read
      ;; holding the pipe alive. Let the reader leave and close its final handle.
      (reset! (:stop-reading? client) true)
      (send! client {:jsonrpc "2.0" :id "release-reader" :method "system.info"})
      (is (= true (deref (:reader-closed client) 10000 ::timeout)))
      (try (send! client {:jsonrpc "2.0" :id "break-output" :method "system.info"})
           (catch java.io.IOException _ nil))
      (is (.waitFor ^Process (:process client) 30 TimeUnit/SECONDS))
      (is (= 0 (.exitValue ^Process (:process client))))
      (with-open [s (store/open! (.resolve root "store"))]
        (is (every? #(= "settled" (:status %)) (store/query s "SELECT status FROM commands" [])))
        (is (= "cancelled" (:status (first (store/query s "SELECT status FROM operations WHERE id='disconnect'" []))))))
      (finally (stop! client)))))

(deftest queued-input-wakes-after-capacity-is-freed-and-completion-races-do-not-lose-input
  (let [root (temp-dir) client (start! root "execute" 1)]
    (try
      (call! client "session.run" {:session "hold" :content "wait" :operation-id "hold"})
      (await-message client #(= "model/delta" (get-in % [:params :event :event/type])))
      (doseq [n (range 3)]
        (call! client "session.run" {:session (str "pending-" n) :content (str "quick-" n) :operation-id (str "pending-" n)}))
      (let [queued (call! client "session.enqueue" {:session "capacity-wakeup" :content "wake me" :input-id "wake"})]
        (is (= "queued" (get-in queued [:result :status])))
        (is (nil? (get-in queued [:result :operation])))
        (call! client "session.cancel" {:session "hold"})
        (let [event (await-message client #(and (= "capacity-wakeup" (get-in % [:params :session/id]))
                                                (= "operation/settled" (get-in % [:params :event :event/type]))))]
          (is (= (:id queued) (get-in event [:params :rpc/request-id])))
          (is (= "echo: wake me" (get-in event [:params :event :operation :result :reply])))))
      (doseq [n (range 20)]
        (call! client "session.enqueue" {:session "racing" :content (str "input-" n) :input-id (str n) :mode "follow-up"}))
      (await-message client #(and (= "racing" (get-in % [:params :session/id]))
                                  (= "echo: input-19" (get-in % [:params :event :operation :result :reply]))))
      (is (empty? (:result (call! client "session.pending" {:session "racing"}))))
      (let [facts (get-in (call! client "session.events" {:session "racing" :limit 1000}) [:result :events])
            claimed (filter #(= "input/claimed" (:event/type %)) facts)]
        (is (= (mapv str (range 20)) (mapv :input/id claimed))))
      (is (= 25 (count (calls root))))
      (finally (stop! client)))))

(deftest protocol-errors-batches-and-notifications-preserve-framing-and-request-ids
  (let [root (temp-dir) client (start! root "execute" 2)]
    (try
      (let [offset (count @(:messages client))]
        (.write ^OutputStream (:input client) (files/utf8 "{broken}\n"))
        (.write ^OutputStream (:input client) (byte-array [(unchecked-byte 0xc3) (unchecked-byte 0x28) (byte 10)]))
        (.flush ^OutputStream (:input client))
        (send! client [{:jsonrpc "2.0" :id "batch-info" :method "system.info"}
                       {:jsonrpc "2.0" :method "session.list"}
                       {:jsonrpc "2.0" :id 12 :method "missing"}
                       13])
        (send! client {:jsonrpc "2.0" :method "missing"})
        (let [response (call! client "system.info" {})
              messages (drop offset @(:messages client))
              batch (first (filter vector? messages))]
          (is (= "2.0" (:jsonrpc response)))
          (is (= ["batch-info" 12 nil] (mapv :id batch)))
          (is (= [-32601 -32600] (mapv #(get-in % [:error :code]) (rest batch))))
          (is (= 2 (count (filter #(and (map? %) (= -32700 (get-in % [:error :code]))) messages))))
          (is (= 4 (count messages)))))
      (let [offset (count @(:messages client))]
        (send! client {:jsonrpc "2.0" :id nil :method "system.info"})
        (is (= "execute" (get-in (await-message client offset #(and (map? %) (nil? (:id %)) (:result %))) [:result :mode]))))
      (is (= -32602 (get-in (call! client "session.run" {:session "missing-content"}) [:error :code])))
      (is (= "operation/options"
             (get-in (call! client "session.run" {:session "blocked" :content "no"
                                                  :options {:limits {:worker-timeout-ms 1}}}) [:error :data :code])))
      (let [offset (count @(:messages client))]
        (.write ^OutputStream (:input client) (files/utf8 (str (apply str (repeat (+ wire/max-frame-bytes 1) "x")) "\n")))
        (.flush ^OutputStream (:input client))
        (is (= "execute" (get-in (call! client "system.info" {}) [:result :mode])))
        (is (= -32700 (get-in (await-message client offset #(and (map? %) (:error %))) [:error :code]))))
      (is (empty? (calls root)))
      (is (empty? @(:wire-errors client)))
      (finally (stop! client)))))
