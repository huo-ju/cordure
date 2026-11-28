(ns ca.jhuo.harness.session-scheduler
  "Serial session execution, queued wakeups and cooperative shutdown.
  Entry points retain their own admission policy and durable receipts."
  (:require [ca.jhuo.harness.app :as app])
  (:import [java.util.concurrent Executors ExecutorService TimeUnit]))

(defn- fail! [code] (throw (ex-info "Host operation failed" {:error/type code})))

(defn open! [host workers max-active-sessions]
  {:host host :executor (Executors/newFixedThreadPool workers) :mutex (Object.)
   :active (atom {}) :wakeups (atom (sorted-map)) :closing? (atom false)
   :max-active-sessions max-active-sessions})

(defn check-admission!
  "Call while holding mutex, before persisting an admission receipt."
  [{:keys [active closing? max-active-sessions]} session-id]
  (when @closing? (fail! :operation/closed))
  (when (contains? @active session-id) (fail! :session/busy))
  (when (>= (count @active) max-active-sessions) (fail! :operation/capacity)))

(defn dispatch!
  "A cancellation racing with an explicit resume must restore the durable pause."
  [host kind session-id input extra signal]
  (let [external (or (:cancelled? extra) (constantly false))
        extra (assoc extra :cancelled? #(or @signal (external)))]
    (try
      (if @signal
        {:state (app/session-state host session-id) :status :incomplete :reason :cancelled}
        (case kind
          :run (app/run-task! host session-id input extra)
          :invoke (app/invoke-tool! host session-id (:tool input) (:arguments input) extra)
          :resume (app/resume! host session-id extra)
          :pump (app/pump! host session-id extra)))
      (finally (when @signal (app/cancel! host session-id))))))

(declare drain!)

(defn start!
  "Run admitted work with a cancellation signal. Settlement and wakeups share
  the admission lock, so new input cannot race past the last completion check."
  [{:keys [mutex active executor] :as scheduler} session-id run! settled!]
  (locking mutex
    (check-admission! scheduler session-id)
    (let [signal (atom false)]
      (swap! active assoc session-id {:signal signal})
      (try
        (.execute ^ExecutorService executor
                  ^Runnable
                  (bound-fn []
                    (let [result (volatile! nil)]
                      (try
                        (vreset! result (run! signal))
                        (finally
                          (locking mutex
                            (swap! active dissoc session-id)
                            (try
                              (when settled! (settled! @result signal))
                              (finally (drain! scheduler)))))))))
        (catch Exception e
          (swap! active dissoc session-id)
          (throw e))))))

(defn- drain!
  "Start pending session callbacks while capacity is available. Caller holds mutex."
  [{:keys [active wakeups closing? max-active-sessions]}]
  (loop [scheduled {}]
    (if-let [[session-id queue]
             (when (and (not @closing?) (< (count @active) max-active-sessions))
               (first (remove #(contains? @active (key %)) @wakeups)))]
      (let [start! (peek queue) remaining (pop queue)]
        (swap! wakeups #(if (seq remaining) (assoc % session-id remaining) (dissoc % session-id)))
        (recur (assoc scheduled session-id (start!))))
      scheduled)))

(defn wake!
  "Coalesce a durable inbox wakeup; only the latest attribution is needed."
  [{:keys [mutex wakeups closing?] :as scheduler} session-id start!]
  (locking mutex
    (when @closing? (fail! :operation/closed))
    (swap! wakeups assoc session-id (conj clojure.lang.PersistentQueue/EMPTY start!))
    (drain! scheduler)))

(defn queue!
  "Preserve ordered local requests, including explicit resume while still busy."
  [{:keys [mutex wakeups closing?] :as scheduler} session-id run!]
  (locking mutex
    (when @closing? (fail! :operation/closed))
    (swap! wakeups update session-id (fnil conj clojure.lang.PersistentQueue/EMPTY)
           #(start! scheduler session-id run! nil))
    (drain! scheduler)))

(defn cancel! [{:keys [host mutex active wakeups]} session-id]
  (locking mutex
    (swap! wakeups dissoc session-id)
    (when-let [signal (get-in @active [session-id :signal])] (reset! signal true))
    (app/cancel! host session-id)))

(defn close!
  "Pause accepted work and wait until every running adapter has settled."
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
