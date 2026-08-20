(ns ca.jhuo.cordure.adapter.database-file
  "Restartable, fsync-backed logical database used by v0.3 integration tests."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import (java.io FileOutputStream OutputStreamWriter)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)))

(defn- empty-state [] {:schema/version 1 :writer-fence 0 :records {} :receipts {}})

(defn- read-state [file]
  (if (.exists (io/file file))
    (edn/read-string (slurp file))
    (empty-state)))

(defn- persist! [file value]
  (let [destination (io/file file)
        parent (or (.getParentFile destination) (io/file "."))
        _ (.mkdirs parent)
        temporary (io/file parent (str "." (.getName destination) ".tmp-"
                                        (System/nanoTime)))]
    (with-open [stream (FileOutputStream. temporary)
                writer (OutputStreamWriter. stream StandardCharsets/UTF_8)]
      (.write writer (pr-str value))
      (.flush writer)
      (.sync (.getFD stream)))
    (Files/move (.toPath temporary) (.toPath destination)
                (into-array StandardCopyOption
                            [StandardCopyOption/ATOMIC_MOVE
                             StandardCopyOption/REPLACE_EXISTING]))
    value))

(defrecord FileDatabaseAdapter [file state lock]
  adapter/BoundaryAdapter
  (execute! [_ intent]
    (locking lock
      (or (get-in @state [:receipts (:idempotency-key intent)])
          (let [fence (long (:fence intent 0))
                current-fence (long (:writer-fence @state 0))]
            (when (< fence current-fence)
              (throw (ex-info "Database writer fence is stale"
                              {:error/type :database/stale-fence
                               :fence fence :current current-fence})))
            (let [key (get-in intent [:payload :key])
                  previous (get-in @state [:records key] ::missing)
                  operation (:operation intent)
                  next-value (get-in intent [:payload :value])
                  result (case operation
                           :database/write {:written true :key key}
                           :database/read {:value (when-not (= ::missing previous)
                                                    previous)}
                           (throw (ex-info "Unsupported file database operation"
                                           {:error/type :database/operation})))
                  receipt (canonical/with-content-id
                           :receipt :receipt/id
                            {:result/version adapter/adapter-result-version
                             :result/type :execute
                             :subject/id (adapter/intent-subject-id intent)
                             :intent/id (:intent/id intent)
                            :operation/id (:operation/id intent)
                            :status :succeeded
                            :external-ref {:database/file (.getAbsolutePath (io/file file))
                                           :key key}
                            :result result
                            :recovery-token
                            (when (= :database/write operation)
                              {:recovery/id (canonical/content-id :recovery intent)
                               :recovery/type :compensate
                               :adapter :database-file
                               :handler :database-file/restore-value
                               :handler/version 1
                               :catalog/id (:catalog/id intent)
                               :fence fence :payload {:key key :previous previous
                                                      :written next-value}})})
                  next-state (cond-> @state
                               true (assoc :writer-fence (max fence current-fence))
                               (= :database/write operation)
                               (assoc-in [:records key] next-value)
                               true (assoc-in [:receipts (:idempotency-key intent)] receipt))]
              (persist! file next-state)
              (reset! state next-state)
              receipt)))))
  (reconcile! [_ intent]
    (if-let [receipt (get-in @state [:receipts (:idempotency-key intent)])]
      (adapter/reconciliation-outcome intent :applied receipt)
        ;; Logical effect and Receipt share one atomic fsync-backed state file,
        ;; so an absent Receipt proves that no database effect was committed.
      (adapter/reconciliation-outcome
       intent :not-executed {:receipt :absent})))
  (recover! [_ token]
    (when-not (and (= :database-file/restore-value (:handler token))
                   (= 1 (:handler/version token)))
      (throw (ex-info "Unsupported file database recovery handler"
                      {:error/type :recovery/handler-version})))
    (locking lock
      (let [{:keys [key previous written]} (:payload token)
            current (get-in @state [:records key] ::missing)]
        (cond
          (= current previous)
          (adapter/recovery-outcome token :already-recovered)
          (not= current written)
          (adapter/recovery-outcome token :conflict
                                    {:key key :expected written :actual current})
          :else
          (let [next-state (if (= ::missing previous)
                             (update @state :records dissoc key)
                             (assoc-in @state [:records key] previous))]
            (persist! file next-state)
            (reset! state next-state)
            (adapter/recovery-outcome token :recovered))))))
  (inspect! [_ external-ref]
    (let [missing (Object.)
          value (get-in @state [:records (:key external-ref)] missing)]
      (if (identical? missing value)
        (adapter/inspection-outcome external-ref :absent)
        (adapter/inspection-outcome external-ref :present value))))
  adapter/ObservationalEquivalence
  (observation-contract [_]
    {:contract/id :database-file/logical-state-v1
     :lease-keys [:schema/version :contract-hash :fence]
     :require-healthy? true})
  (equivalent? [_ lease-a lease-b contract]
    (and (adapter/contract-equivalent? lease-a lease-b contract)
         (= (select-keys @state [:schema/version :writer-fence :records])
            (:logical-state lease-b)))))

(defn file-database-adapter [file]
  (->FileDatabaseAdapter file (atom (read-state file)) (Object.)))

(defn logical-state [adapter]
  (select-keys @(:state adapter) [:schema/version :writer-fence :records]))
