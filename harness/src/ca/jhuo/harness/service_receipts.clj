(ns ca.jhuo.harness.service-receipts
  "Durable receipts for host service effects. A receipt never authorizes replay."
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]))

(def prefix "platform.receipt/")

(defn- key-for [id]
  (when-not (and (string? id) (<= 1 (count id) 1024))
    (throw (ex-info "Invalid receipt identity" {:error/type :service/receipt-id})))
  (str prefix (files/sha256 id)))

(defn public [receipt]
  (dissoc receipt :binding))

(defn get-receipt [s id owner]
  (when-let [value (store/meta-value s (key-for id))]
    (when (and owner (not= owner (:session/id value)))
      (throw (ex-info "Receipt belongs to another session" {:error/type :service/receipt-access})))
    (public value)))

(defn interrupt! [s]
  (store/transaction!
   s
   (fn [s]
     (doseq [{:keys [key data]} (store/query s "SELECT key,data FROM meta WHERE key LIKE 'platform.receipt/%'" [])
             :let [receipt (files/decode data)] :when (= "running" (:status receipt))]
       (store/set-meta! s key (assoc receipt :status "unknown" :reason "host-restarted"
                                    :finished-at (System/currentTimeMillis)))))))

(defn execute!
  "Persist before calling f. A repeated identity returns its receipt, including
  running/unknown outcomes. Callback failures after admission are conservatively
  unknown. JVM errors still propagate after attempting to settle the receipt."
  [s id owner kind input recovering? f]
  (let [key (key-for id) binding (files/digest [owner kind input])
        admission
        (store/transaction!
         s
         (fn [s]
           (if-let [previous (store/meta-value s key)]
             (do
               (when-not (= binding (:binding previous))
                 (throw (ex-info "Receipt identity has different input" {:error/type :service/receipt-conflict})))
               {:previous previous})
             (let [receipt (cond-> {:receipt/id id :session/id owner :kind kind :binding binding
                                   :status (if recovering? "unknown" "running")
                                   :started-at (System/currentTimeMillis)}
                             recovering? (assoc :reason "interrupted-without-receipt"))]
               (store/set-meta! s key receipt)
               (if recovering? {:previous receipt} {:claim receipt})))))]
    (if-let [previous (:previous admission)]
      (assoc (public previous) :recovered true)
      (let [[outcome fatal] (try [{:status "completed" :result (f)} nil]
                                 (catch Throwable error
                                   [{:status "unknown"
                                     :reason (or (:error/type (ex-data error)) :service/failed)}
                                    (when-not (instance? Exception error) error)]))
            receipt (merge (:claim admission) outcome {:finished-at (System/currentTimeMillis)})]
        (try
          (store/set-meta! s key receipt)
          (catch Throwable settlement-error
            (if fatal
              (when-not (identical? fatal settlement-error)
                (.addSuppressed ^Throwable fatal settlement-error))
              (throw settlement-error))))
        (when fatal (throw fatal))
        (assoc (public receipt) :recovered false)))))
