(ns ca.jhuo.cordure.progress-spec
  "Single inventory and lookup policy for durable progress obligations."
  (:require [ca.jhuo.cordure.kernel.shared :as shared]))
(def kind-sources
  [[:run :table :runs] [:command :table :commands]
   [:stream :table :streams] [:intent :table :intents]
   [:outbox :table :outbox] [:recovery :table :recoveries]
   [:release :table :leases] [:drain :table :generations]
   [:generation-release :table :generation-releases]
   [:transition :table :transitions] [:process :table :processes]
   [:broker-request :borrower :broker-request]])
(def ^:private source-by-kind
  (into {} (map (fn [[kind source location]] [kind [source location]])
                kind-sources)))
(defn record [state kind id]
  (if-let [[source location] (get source-by-kind kind)]
    (shared/require-entity state
                           (if (= :table source) location :borrowers)
                           (if (= :table source) id
                               (shared/borrower-id location id)))
    (shared/fail "Unsupported progress obligation"
                 {:error/type :progress/unsupported-kind :kind kind})))
(defn records [state]
  (mapcat
   (fn [[kind source location]]
     (if (= :table source)
       (for [[id value] (get state location)] [kind id value])
       (for [[[borrower-kind id] value] (:borrowers state)
             :when (= location borrower-kind)] [kind id value])))
   kind-sources))
(defn authority-view [state]
  {:command-cleanup-intent-ids
   (into #{}
         (keep (fn [receipt-id]
                 (let [receipt (get-in state [:receipts receipt-id])]
                   (when (:recovery-token receipt) (:intent/id receipt)))))
         (:trusted-receipt-ids state))})
