(ns ca.jhuo.harness.operations
  "Durable receipts for asynchronous host operations. Restart never dispatches work."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.events :as events]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.sessions :as sessions]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str])
  (:import [java.time Instant]
           [java.util UUID]
           [java.util.concurrent Executors ExecutorService TimeUnit]))

(defn- fail! [code] (throw (ex-info "Host operation failed" {:error/type code})))
(defn- now [] (str (Instant/now)))

(defn options!
  "Remote callers may change task budgets, never worker containment limits."
  [options]
  (when-not (and (map? options) (every? #{:limits :required-capabilities} (keys options))
                 (or (not (contains? options :limits))
                     (and (map? (:limits options))
                          (every? #{:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms}
                                  (keys (:limits options)))
                          (every? #(or (nil? %) (and (integer? %) (<= 1 % 1000000000000)))
                                  (vals (:limits options))))))
    (fail! :operation/options))
  (when (contains? options :required-capabilities)
    (contracts/requirements! (:required-capabilities options)))
  options)

(defn content! [content]
  (when-not (and (string? content) (not (str/blank? content))
                 (<= (alength (files/utf8 content)) 262144))
    (fail! :operation/content))
  content)

(defn get-operation [s id]
  (sessions/valid-id! id)
  (when (store/table-exists? s "operations")
    (some-> (first (store/query s "SELECT data FROM operations WHERE id=?" [id])) :data files/decode)))

(defn list-operations [s session-id limit]
  (when session-id (sessions/valid-id! session-id))
  (when-not (and (integer? limit) (<= 1 limit 1000)) (fail! :operation/limit))
  (if-not (store/table-exists? s "operations") []
    (mapv (comp files/decode :data)
        (if session-id
          (store/query s "SELECT data FROM operations WHERE session_id=? ORDER BY rowid DESC LIMIT ?" [session-id limit])
          (store/query s "SELECT data FROM operations ORDER BY rowid DESC LIMIT ?" [limit])))))

(defn- put! [s operation]
  (store/execute! s "INSERT INTO operations(id,session_id,status,data) VALUES (?,?,?,?) ON CONFLICT(id) DO UPDATE SET status=excluded.status,data=excluded.data"
                  [(:operation/id operation) (:session/id operation) (name (:status operation)) (files/encode operation)])
  operation)

(defn public-receipt [operation]
  (dissoc operation :input :options :signature))

(declare submit-locked! drain-wakeups!)

(defn- eligible? [host session-id]
  (let [state (app/session-state host session-id)]
    (and (= :idle (:phase state)) (not (:paused? state)) (seq (:inbox state))
         (or (nil? (:last-status state)) (= :completed (:last-status state))))))

(defn- notify! [controller operation event]
  (events/notify! (:on-event controller)
                  {:operation/id (:operation/id operation) :rpc/request-id (:rpc/request-id operation)
                   :session/id (:session/id operation) :event event}))

(defn- execute! [{:keys [host mutex active closing?] :as controller} operation signal]
  (let [s (:store host) id (:operation/id operation) session-id (:session/id operation)
        completed (atom nil)]
    (try
      (let [running (locking mutex
                      (when-not @signal
                        (let [value (assoc operation :status :running :started-at (now)
                                          :before-seq (:event/seq (app/session-state host session-id)))]
                          (put! s value) value)))
            outcome
            (if running
              (let [extra (merge (:options operation)
                                 {:cancelled? #(boolean @signal)
                                  :on-event #(notify! controller operation %)})
                    result (case (:operation/type operation)
                             :run (app/run-task! host session-id (:input operation) extra)
                             :invoke (app/invoke-tool! host session-id (get-in operation [:input :tool])
                                                       (get-in operation [:input :arguments]) extra)
                             :resume (app/resume! host session-id extra)
                             :pump (app/pump! host session-id extra))]
                (assoc running :status (cond @signal :cancelled
                                              (= :failed (:status result)) :failed
                                              (= :cancelled (:reason result)) :cancelled
                                              :else :completed)
                       :result (select-keys result [:status :reason :reply :result :turns :completed-inputs])))
              (assoc operation :status :cancelled :result {:status :incomplete :reason :cancelled}))]
        ;; run/resume deliberately unpause a session. A cancellation racing with
        ;; their start is also supplied as an external signal and restored here.
        (when @signal (app/cancel! host session-id))
        (let [settled (assoc outcome :finished-at (now)
                                    :after-seq (:event/seq (app/session-state host session-id)))]
          (put! s settled)
          (reset! completed settled)))
      (catch Exception e
        (when @signal (app/cancel! host session-id))
        (let [settled (assoc (or (get-operation s id) operation)
                             :status :failed :finished-at (now)
                             :error {:code (or (:error/type (ex-data e)) :operation/failed)})]
          (put! s settled)
          (reset! completed settled)))
      (finally
        (locking mutex
          (swap! active dissoc session-id)
          ;; enqueue! shares this lock. An input racing with completion either
          ;; belongs to this execution or schedules exactly one later pump.
          (when (and (not @closing?) (not @signal) (eligible? host session-id))
            (swap! (:wakeups controller) assoc session-id (:rpc/request-id operation)))
          (when-let [settled @completed]
            (notify! controller operation {:event/type :operation/settled :operation (public-receipt settled)}))
          (drain-wakeups! controller))))))

(defn open!
  [host {:keys [workers max-active-sessions on-event default-options]
         :or {workers 4 max-active-sessions 32 default-options {}}}]
  (when-not (and (integer? workers) (<= 1 workers 32)
                 (integer? max-active-sessions) (<= workers max-active-sessions 128))
    (fail! :operation/config))
  (options! default-options)
  (store/transaction!
   (:store host)
   (fn [s]
     (doseq [row (store/query s "SELECT data FROM operations WHERE status IN ('queued','running')" [])]
       (put! s (assoc (files/decode (:data row)) :status :interrupted :finished-at (now)
                          :error {:code :operation/host-restarted})))))
  {:host host :executor (Executors/newFixedThreadPool workers) :mutex (Object.)
   :active (atom {}) :wakeups (atom (sorted-map)) :closing? (atom false) :max-active-sessions max-active-sessions
   :default-options default-options :on-event on-event})

(defn- submit-locked!
  [{:keys [host active closing? executor max-active-sessions default-options] :as controller}
   kind session-id input options operation-id request-id]
  (when @closing? (fail! :operation/closed))
  (when-not (#{:run :resume :pump :invoke} kind) (fail! :operation/type))
  (sessions/valid-id! session-id)
  (when (= :run kind) (content! input))
  (when (= :invoke kind)
    (when-not (and (map? input) (= #{:tool :arguments} (set (keys input)))
                   (string? (:tool input)) (<= 1 (count (:tool input)) 128) (map? (:arguments input))
                   (<= (alength (files/utf8 (files/encode input))) 1048576))
      (fail! :operation/tool-input)))
  (options! options)
  (let [id (sessions/valid-id! (or operation-id (str (UUID/randomUUID))))
        options (merge-with (fn [a b] (if (and (map? a) (map? b)) (merge a b) b)) default-options options)
        signature (files/digest [kind session-id input options])
        previous (get-operation (:store host) id)]
    (if previous
      (do (when-not (= signature (:signature previous)) (fail! :operation/id-conflict))
          (assoc (public-receipt previous) :replayed? true))
      (do
        (when (contains? @active session-id) (fail! :session/busy))
        (when (>= (count @active) max-active-sessions) (fail! :operation/capacity))
        (let [operation {:format 1 :operation/id id :rpc/request-id request-id :session/id session-id
                         :operation/type kind :input input :options options :signature signature
                         :status :queued :created-at (now)}
              signal (atom false)]
          (put! (:store host) operation)
          (swap! active assoc session-id {:operation/id id :signal signal})
          (try
            (.execute ^ExecutorService executor ^Runnable (bound-fn [] (execute! controller operation signal)))
            (catch Exception e
              (swap! active dissoc session-id)
              (put! (:store host) (assoc operation :status :failed :finished-at (now)
                                                   :error {:code :operation/scheduling}))
              (throw e)))
          (public-receipt operation))))))

(defn- drain-wakeups! [{:keys [host active wakeups closing? max-active-sessions] :as controller}]
  (loop [scheduled {}]
    (if (and (not @closing?) (< (count @active) max-active-sessions) (seq @wakeups))
      (let [[session-id request-id] (first @wakeups)]
        (swap! wakeups dissoc session-id)
        (if (and (not (contains? @active session-id)) (eligible? host session-id))
          (let [receipt (submit-locked! controller :pump session-id nil {} nil request-id)]
            (recur (assoc scheduled session-id receipt)))
          (recur scheduled)))
      scheduled)))

(defn submit!
  [{:keys [mutex] :as controller} kind session-id input options operation-id request-id]
  (locking mutex
    (submit-locked! controller kind session-id input options operation-id request-id)))

(defn enqueue!
  [{:keys [mutex] :as controller} session-id content options request-id]
  (content! content)
  (options! (select-keys options [:limits :required-capabilities]))
  (locking mutex
    (when @(:closing? controller) (fail! :operation/closed))
    (when (and (not (contains? @(:active controller) session-id))
               (not (contains? @(:wakeups controller) session-id))
               (>= (count @(:wakeups controller)) (* 4 (:max-active-sessions controller))))
      (fail! :operation/capacity))
    (let [queued (app/enqueue! (:host controller) session-id content options)
          _ (when (and (not (contains? @(:active controller) session-id))
                       (eligible? (:host controller) session-id))
              (swap! (:wakeups controller) assoc session-id request-id))
          operation (get (drain-wakeups! controller) session-id)]
      (cond-> queued operation (assoc :operation operation)))))

(defn cancel! [{:keys [mutex] :as controller} session-id]
  (locking mutex
    (swap! (:wakeups controller) dissoc session-id)
    (when-let [signal (get-in @(:active controller) [session-id :signal])] (reset! signal true))
    (app/cancel! (:host controller) session-id)))

(defn close!
  "Pause accepted work and wait for the running adapter's durable settlement."
  [{:keys [host mutex active wakeups closing? executor]}]
  (locking mutex
    (when (compare-and-set! closing? false true)
      (doseq [[session-id {:keys [signal]}] @active]
        (reset! signal true)
        (app/cancel! host session-id))
      (doseq [session-id (keys @wakeups)] (app/cancel! host session-id))
      (reset! wakeups (sorted-map))
      (.shutdown ^ExecutorService executor)))
  (loop []
    (when-not (.awaitTermination ^ExecutorService executor 100 TimeUnit/MILLISECONDS) (recur))))
