(ns ca.jhuo.harness.operations
  "Durable receipts for asynchronous host operations. Restart never dispatches work."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.events :as events]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.sessions :as sessions]
            [ca.jhuo.harness.session-scheduler :as scheduler]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str])
  (:import [java.time Instant]
           [java.util UUID]))

(defn- fail! [code] (throw (ex-info "Host operation failed" {:error/type code})))
(defn- now [] (str (Instant/now)))

(defn options!
  "Remote callers may change task budgets, never worker containment limits."
  [options]
  (when-not (and (map? options) (every? #{:limits :required-capabilities} (keys options))
                 (or (not (contains? options :limits))
                     (contracts/task-budgets? (:limits options))))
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

(declare submit-locked! wake!)

(defn- eligible? [host session-id]
  (let [state (app/session-state host session-id)]
    (and (= :idle (:phase state)) (not (:paused? state)) (seq (:inbox state))
         (or (nil? (:last-status state)) (= :completed (:last-status state))))))

(defn- notify! [controller operation event]
  (events/notify! (:on-event controller)
                  {:operation/id (:operation/id operation) :rpc/request-id (:rpc/request-id operation)
                   :session/id (:session/id operation) :event event}))

(defn- execute! [{:keys [host mutex] :as controller} operation signal]
  (let [s (:store host) id (:operation/id operation) session-id (:session/id operation)]
    (try
      (let [running (locking mutex
                      (when-not @signal
                        (let [value (assoc operation :status :running :started-at (now)
                                          :before-seq (:event/seq (app/session-state host session-id)))]
                          (put! s value) value)))
            outcome
            (if running
              (let [extra (assoc (:options operation) :on-event #(notify! controller operation %))
                    result (scheduler/dispatch! host (:operation/type operation) session-id (:input operation) extra signal)]
                (assoc running :status (cond @signal :cancelled
                                              (= :failed (:status result)) :failed
                                              (= :cancelled (:reason result)) :cancelled
                                              :else :completed)
                       :result (select-keys result [:status :reason :reply :result :turns :completed-inputs])))
              (assoc operation :status :cancelled :result {:status :incomplete :reason :cancelled}))]
        (put! s (assoc outcome :finished-at (now)
                              :after-seq (:event/seq (app/session-state host session-id)))))
      (catch Exception e
        (put! s (assoc (or (get-operation s id) operation)
                       :status :failed :finished-at (now)
                       :error {:code (or (:error/type (ex-data e)) :operation/failed)}))))))

(defn- completed! [controller operation settled signal]
  (when settled
    (notify! controller operation {:event/type :operation/settled :operation (public-receipt settled)}))
  (when (and (not @(:closing? controller)) (not @signal)
             (eligible? (:host controller) (:session/id operation)))
    (wake! controller (:session/id operation) (:rpc/request-id operation))))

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
  (assoc (scheduler/open! host workers max-active-sessions)
         :default-options default-options :on-event on-event))

(defn- submit-locked!
  [{:keys [host closing? default-options] :as controller}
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
        (scheduler/check-admission! controller session-id)
        (let [operation {:format 1 :operation/id id :rpc/request-id request-id :session/id session-id
                         :operation/type kind :input input :options options :signature signature
                         :status :queued :created-at (now)}]
          (put! (:store host) operation)
          (try
            (scheduler/start! controller session-id #(execute! controller operation %)
                              #(completed! controller operation %1 %2))
            (catch Exception e
              (put! (:store host) (assoc operation :status :failed :finished-at (now)
                                                   :error {:code :operation/scheduling}))
              (throw e)))
          (public-receipt operation))))))

(defn- wake! [controller session-id request-id]
  (scheduler/wake! controller session-id
                   #(when (eligible? (:host controller) session-id)
                      (submit-locked! controller :pump session-id nil {} nil request-id))))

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
          scheduled (when (and (not (contains? @(:active controller) session-id))
                               (eligible? (:host controller) session-id))
                      (wake! controller session-id request-id))
          operation (get scheduled session-id)]
      (cond-> queued operation (assoc :operation operation)))))

(defn cancel! [controller session-id]
  (scheduler/cancel! controller session-id))

(defn close! [controller]
  (scheduler/close! controller))
