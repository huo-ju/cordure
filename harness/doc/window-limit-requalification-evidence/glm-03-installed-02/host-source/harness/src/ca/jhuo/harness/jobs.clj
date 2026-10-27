(ns ca.jhuo.harness.jobs
  "Owned background work with durable admission, bounded concurrency and logs.
  Reopening reaps old process groups and records uncertainty; it runs no jobs."
  (:require [ca.jhuo.harness.command-tools :as commands]
            [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption OpenOption]
           [java.nio.file.attribute PosixFilePermissions]
           [java.util.concurrent ArrayBlockingQueue ThreadPoolExecutor ThreadPoolExecutor$AbortPolicy ThreadFactory TimeUnit]))

(def terminal? #{"completed" "failed" "cancelled" "unknown" "interrupted"})
(defn- fail! [code] (throw (ex-info "Background job rejected" {:error/type code})))
(defn- valid-id! [id]
  (when-not (and (string? id) (<= 1 (count id) 1024)) (fail! :job/id))
  id)
(defn- key-for [id] (str "platform.job/" (files/sha256 (valid-id! id))))
(defn- directory [runtime id] (.resolve (:root runtime) (files/sha256 (valid-id! id))))
(defn- raw [runtime id] (store/meta-value (:store runtime) (key-for id)))
(defn- public [job] (dissoc job :binding :prepared))
(defn- save! [runtime job] (store/set-meta! (:store runtime) (key-for (:job/id job)) job))

(defn configure! [options]
  (when-not (and (map? options) (every? #{:max-running :max-queued :profiles} (keys options))
                 (map? (:profiles options)) (<= (count (:profiles options)) 32))
    (fail! :job/config))
  (let [config (merge {:max-running 4 :max-queued 32} options)]
    (when-not (and (integer? (:max-running config)) (<= 1 (:max-running config) 16)
                   (integer? (:max-queued config)) (<= 1 (:max-queued config) 256)) (fail! :job/config))
    (doseq [[name {:keys [argv cwd allow-arguments? timeout-ms] :as profile}] (:profiles config)]
      (when-not (and (string? name) (re-matches #"[A-Za-z][A-Za-z0-9_-]{0,63}" name)
                     (map? profile) (every? #{:argv :cwd :allow-arguments? :timeout-ms} (keys profile))
                     (vector? argv) (<= 1 (count argv) 128)
                     (every? #(and (string? %) (<= (count %) 8192) (not (str/includes? % "\u0000"))) argv)
                     (seq (first argv)) (or (nil? cwd) (string? cwd))
                     (or (nil? allow-arguments?) (boolean? allow-arguments?))
                     (or (nil? timeout-ms) (and (integer? timeout-ms) (<= 1 timeout-ms 86400000))))
        (fail! :job/profile)))
    config))

(defn get-job [runtime id owner]
  (let [job (or (raw runtime id) (fail! :job/not-found))]
    (when (and owner (not= owner (:session/id job))) (fail! :job/access))
    (public job)))

(defn list-jobs
  ([runtime owner] (list-jobs runtime owner 0 100))
  ([runtime owner after limit]
   (when-not (and (integer? after) (<= 0 after) (integer? limit) (<= 1 limit 200)) (fail! :job/page))
   (let [page (loop [cursor after found []]
                (let [rows (store/query (:store runtime)
                                        "SELECT rowid AS cursor,data FROM meta WHERE key LIKE 'platform.job/%' AND rowid>? ORDER BY rowid LIMIT 256" [cursor])
                      eligible (keep (fn [row]
                                       (let [job (files/decode (:data row))]
                                         (when (or (nil? owner) (= owner (:session/id job)))
                                           {:cursor (:cursor row) :job (dissoc (public job) :result)}))) rows)
                      page (vec (take (inc limit) (concat found eligible)))]
                  (if (or (> (count page) limit) (< (count rows) 256)) page
                      (recur (:cursor (last rows)) page))))]
     {:jobs (mapv #(assoc (:job %) :cursor (:cursor %)) (take limit page))
      :next-cursor (when (> (count page) limit) (:cursor (nth page (dec limit))))})))

(defn- receipt [runtime job]
  (let [path (.resolve (directory runtime (:job/id job)) (str "receipt-" (:attempt job) ".edn"))]
    (when (Files/isRegularFile path (make-array LinkOption 0))
      (let [value (files/decode (files/read-bounded path 2097152))]
        (when-not (= (:binding job) (:binding value)) (fail! :job/receipt))
        (doseq [[name digest] (:hashes value)]
          (when-not (contains? #{"stdout" "stderr" (str "events-" (:attempt job)) (str "reply-" (:attempt job))} name)
            (fail! :job/receipt))
          (when-not (= digest (files/sha256-file (.resolve (directory runtime (:job/id job)) name)))
            (fail! :job/log-digest)))
        (:outcome value)))))

(defn open! [s config coding agent-run! agent-reap!]
  (let [root (files/mkdirs! (.resolve (:root s) "background-jobs"))
        _ (Files/setPosixFilePermissions root (PosixFilePermissions/fromString "rwx------"))
        runtime {:store s :config config :coding coding :agent-run! agent-run! :root root
                 :active (atom {}) :mutex (Object.) :closed? (atom false)}
        executor (ThreadPoolExecutor.
                  (:max-running config) (:max-running config) 0 TimeUnit/MILLISECONDS
                  (ArrayBlockingQueue. (+ (:max-running config) (:max-queued config)))
                  (reify ThreadFactory
                    (newThread [_ runnable] (doto (Thread. runnable "harness-background-job") (.setDaemon true))))
                  (ThreadPoolExecutor$AbortPolicy.))]
    (try
      (doseq [{:keys [data]} (store/query s "SELECT data FROM meta WHERE key LIKE 'platform.job/%'" [])
              :let [job (files/decode data)] :when (#{"queued" "running"} (:status job))]
        (when (= "agent" (:kind job)) (agent-reap! job (directory runtime (:job/id job))))
        (when-let [unit (get-in job [:prepared :unit])]
          (when-not (re-matches #"cordure-job-[0-9a-f]{64}\.service" unit) (fail! :job/identity))
          (containment/ensure-stopped! unit (containment/launcher-environment)))
        (save! runtime (merge job (or (receipt runtime job)
                                      {:status (if (or (= "queued" (:status job)) (= "agent" (:kind job)))
                                                 "interrupted" "unknown")
                                       :reason "host-restarted"})
                              {:recovered true :finished-at (System/currentTimeMillis)})))
      (assoc runtime :executor executor)
      (catch Throwable e (.shutdownNow executor) (throw e)))))

(defn prepare-command! [runtime profile-name arguments]
  (let [profile (or (get-in runtime [:config :profiles profile-name]) (fail! :job/profile))
        command-runtime (get-in runtime [:coding :commands])]
    (when-not command-runtime (fail! :job/coding-unavailable))
    (when-not (and (vector? arguments) (<= (count arguments) 128)
                   (every? #(and (string? %) (<= (count %) 8192) (not (str/includes? % "\u0000"))) arguments)
                   (or (empty? arguments) (true? (:allow-arguments? profile)))) (fail! :job/arguments))
    (workspace/target! (:workspace command-runtime) (get profile :cwd ".") true)
    {:argv (into (:argv profile) arguments) :cwd (get profile :cwd ".") :timeout-ms (:timeout-ms profile)}))

(defn- run-command! [runtime job signal]
  (let [command-runtime (get-in runtime [:coding :commands])
        limits (:limits command-runtime) prepared (:prepared job) unit (:unit prepared)
        dir (directory runtime (:job/id job)) environment (:environment command-runtime)
        result (process/run!
                {:argv (into (containment/service-args unit
                              {:memory-bytes (:command-memory-bytes limits) :tasks (:command-tasks limits)
                               :cpu-percent 100 :file-bytes (:command-file-bytes limits) :open-files 256}
                              (:timeout-ms prepared))
                             (commands/sandbox-args command-runtime prepared))
                 :environment environment :timeout-ms (:timeout-ms prepared)
                 :output-bytes (:command-output-bytes limits) :cancelled? #(deref signal)
                 :stdout-file (.resolve dir "stdout") :stderr-file (.resolve dir "stderr")
                 :stop! #(containment/stop! unit environment)})]
    (containment/ensure-stopped! unit environment)
    {:status (cond @signal "cancelled"
                   (and (= :exited (:status result)) (zero? (:exit result))) "completed"
                   :else "failed")
     :result (select-keys result [:status :exit :bytes :elapsed-ms])}))

(defn- run-job! [{:keys [mutex] :as runtime} id signal done]
  (try
    (let [job (locking mutex
                (let [job (raw runtime id)]
                  (when-not @signal (save! runtime (assoc job :status "running" :running-at (System/currentTimeMillis))))
                  (assoc job :status (if @signal "cancelled" "running"))))
          outcome (try
                    (if @signal {:status "cancelled"}
                        (case (:kind job)
                          "command" (run-command! runtime job signal)
                          "agent" ((:agent-run! runtime) job signal (directory runtime id))
                          (fail! :job/kind)))
                    (catch Exception e {:status "unknown" :reason (or (:error/type (ex-data e)) :job/failed)}))
          outcome (assoc outcome :finished-at (System/currentTimeMillis))
          hashes (into {} (for [name ["stdout" "stderr" (str "events-" (:attempt job)) (str "reply-" (:attempt job))]
                               :let [path (.resolve (directory runtime id) name)]
                               :when (Files/isRegularFile path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))]
                           [name (files/sha256-file path)]))
          record {:binding (:binding job) :outcome outcome :hashes hashes}
          path (.resolve (directory runtime id) (str "receipt-" (:attempt job) ".edn"))]
      (files/write-new! path (files/encode record))
      (files/sync-directory! (directory runtime id))
      (save! runtime (merge (raw runtime id) outcome)))
    (catch Exception _
      ;; A failed receipt write cannot prove completion, even when execution
      ;; returned successfully. Keep that uncertainty queryable until restart.
      (save! runtime (assoc (raw runtime id) :status "unknown" :reason :job/settlement
                                                :finished-at (System/currentTimeMillis))))
    (finally
      (locking mutex (swap! (:active runtime) dissoc id))
      (deliver done true))))

(defn submit!
  "Prepared data is already authorized. Duplicate identities return the original
  job; changing input under an identity fails. The caller never waits for the job."
  [{:keys [mutex] :as runtime} id owner kind profile input prepared context]
  (valid-id! id)
  (valid-id! owner)
  (when-not (#{"command" "agent"} kind) (fail! :job/kind))
  (let [binding (files/digest [owner kind profile input])]
    (locking mutex
      (if-let [previous (raw runtime id)]
        (do (when-not (= binding (:binding previous)) (fail! :job/conflict)) (public previous))
        (do
          (when @(:closed? runtime) (fail! :job/closed))
          (driver/check-context! context)
          (when (>= (count @(:active runtime)) (+ (get-in runtime [:config :max-running])
                                                 (get-in runtime [:config :max-queued])))
            (fail! :job/capacity))
          (let [signal (atom false) done (promise)
                prepared (if (fn? prepared) (prepared) prepared)
                prepared (cond-> prepared (= kind "command")
                           (assoc :unit (str "cordure-job-" (files/digest [(str (:root runtime)) id]) ".service")))
                job {:job/id id :session/id owner :kind kind :profile profile :status "queued"
                     :binding binding :prepared prepared :attempt 1 :created-at (System/currentTimeMillis)}
                dir (files/mkdirs! (directory runtime id))]
            (Files/setPosixFilePermissions dir (PosixFilePermissions/fromString "rwx------"))
            (save! runtime job)
            (swap! (:active runtime) assoc id {:signal signal :done done})
            (try
              (.execute ^ThreadPoolExecutor (:executor runtime) ^Runnable (bound-fn [] (run-job! runtime id signal done)))
              (catch Exception e
                (swap! (:active runtime) dissoc id)
                (save! runtime (assoc job :status "failed" :reason :job/admission))
                (deliver done true)
                (throw e)))
            (public job)))))))

(defn resume-agent! [{:keys [mutex] :as runtime} id owner context]
  (locking mutex
    (get-job runtime id owner)
    (when (contains? @(:active runtime) id) (fail! :job/busy))
    (let [job (raw runtime id)]
      (when-not (and (= "agent" (:kind job)) (#{"interrupted" "unknown"} (:status job)))
        (fail! :job/not-resumable))
      (when @(:closed? runtime) (fail! :job/closed))
      (driver/check-context! context)
      (when (>= (count @(:active runtime)) (+ (get-in runtime [:config :max-running])
                                             (get-in runtime [:config :max-queued]))) (fail! :job/capacity))
      (let [signal (atom false) done (promise)
            next (-> job (dissoc :result :reason :finished-at :cancel-requested :recovered)
                     (assoc :status "queued" :resume? true) (update :attempt inc))]
        (save! runtime next)
        (swap! (:active runtime) assoc id {:signal signal :done done})
        (try
          (.execute ^ThreadPoolExecutor (:executor runtime) ^Runnable (bound-fn [] (run-job! runtime id signal done)))
          (catch Exception e
            (swap! (:active runtime) dissoc id)
            (save! runtime job)
            (deliver done true)
            (throw e)))
        (public next)))))

(defn cancel! [{:keys [mutex] :as runtime} id owner]
  (locking mutex
    (get-job runtime id owner)
    (when-let [{:keys [signal]} (get @(:active runtime) id)]
      (reset! signal true)
      (let [job (raw runtime id)]
        (save! runtime (cond-> (assoc job :cancel-requested true)
                        (= "queued" (:status job))
                        (assoc :status "cancelled" :finished-at (System/currentTimeMillis))))))
    (get-job runtime id owner)))

(defn join!
  "Wait up to wait-ms for a terminal receipt, without cancelling background work."
  [runtime id owner wait-ms context]
  (when-not (and (integer? wait-ms) (<= 0 wait-ms 30000)) (fail! :job/wait))
  (let [end (+ (System/nanoTime) (* 1000000 wait-ms))]
    (loop []
      (driver/check-context! context)
      (let [job (get-job runtime id owner)]
        (if (or (terminal? (:status job)) (>= (System/nanoTime) end)) job
            (do (Thread/sleep 10) (recur)))))))

(defn output!
  ([runtime id owner stream offset limit] (output! runtime id owner stream offset limit nil))
  ([runtime id owner stream offset limit attempt]
  (let [job (get-job runtime id owner)]
    (when-not (and (#{"stdout" "stderr" "events" "reply"} stream) (pos-int? offset) (integer? limit) (<= 1 limit 2000))
      (fail! :job/output-page))
    (let [attempt (or attempt (:attempt job))
          _ (when-not (and (integer? attempt) (<= 1 attempt (:attempt job))) (fail! :job/output-page))
          outcome (receipt runtime (assoc (raw runtime id) :attempt attempt))
          job (if (= attempt (:attempt job)) job (merge {:status "interrupted" :kind (:kind job)} outcome))
          path (.resolve (directory runtime id) (if (#{"events" "reply"} stream) (str stream "-" attempt) stream))]
      (if-not (Files/isRegularFile path (make-array LinkOption 0))
        {:job/id id :stream stream :available false :status (:status job)}
        (with-open [in (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
          (let [bound (case stream
                        "events" 1048576
                        "reply" 8388608
                        (or (get-in runtime [:coding :commands :limits :command-output-bytes])
                            (get-in (store/active-installation (:store runtime)) [:config :coding :limits :command-output-bytes])
                            (:command-output-bytes commands/defaults)))
                bytes (.readNBytes in (int (inc bound)))]
            (when (> (alength bytes) bound) (fail! :job/output-limit))
            (merge {:job/id id :stream stream :available true :status (:status job)
                    :settled (boolean (terminal? (:status job)))
                    :output-complete (boolean (if (= "command" (:kind job))
                                                (= :exited (get-in job [:result :status]))
                                                (#{"completed" "failed" "cancelled"} (:status job))))}
                   (workspace/window (String. bytes java.nio.charset.StandardCharsets/UTF_8) offset limit 65536)))))))))

(defn artifact! [runtime id owner path offset limit attempt]
  (let [job (get-job runtime id owner) attempt (or attempt (:attempt job))]
    (when-not (and (string? path) (pos-int? offset) (integer? limit) (<= 1 limit 2000)
                   (integer? attempt) (<= 1 attempt (:attempt job))) (fail! :job/artifact-page))
    (let [outcome (receipt runtime (assoc (raw runtime id) :attempt attempt))
          descriptor (first (filter #(= path (:path %)) (get-in outcome [:result :files])))
          _ (when-not descriptor (fail! :job/artifact-unavailable))
          artifact (.resolve (directory runtime id) (str "artifacts-" attempt "/" (files/sha256 path)))
          content (files/read-bounded artifact 524288)]
      (when-not (= (:sha256 descriptor) (files/sha256 content)) (fail! :job/artifact-digest))
      (merge {:job/id id :path path :attempt attempt :sha256 (:sha256 descriptor)}
             (workspace/window content offset limit 65536)))))

(defn close! [{:keys [mutex] :as runtime}]
  (locking mutex
    (reset! (:closed? runtime) true)
    (doseq [[_ {:keys [signal]}] @(:active runtime)] (reset! signal true))
    (.shutdown ^ThreadPoolExecutor (:executor runtime)))
  ;; Every admitted job must publish its receipt before the owning store closes.
  (while (not (.awaitTermination ^ThreadPoolExecutor (:executor runtime) 100 TimeUnit/MILLISECONDS)))
  true)
