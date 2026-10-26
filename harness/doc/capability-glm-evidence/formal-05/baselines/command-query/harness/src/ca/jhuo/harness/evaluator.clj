(ns ca.jhuo.harness.evaluator
  "Host-owned evaluation. Candidates supply results, never scores or acceptance."
  (:require [ca.jhuo.harness.assessment :as assessment]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.worker :as worker]
            [clojure.set :as set]))

(defn evaluate!
  [{:keys [store worker binding previous-package-id preflight-error]} command context]
  (let [id (str "evaluation-" (files/sha256 (str (:command/id command) "/" (:attempt command))))
        package-id (:package-id binding)
        package (packages/verify! store package-id (:id worker))
        registry (:task-registry worker)
        contract (tasks/resolve! registry (:manifest package))
        capabilities (set (get-in package [:manifest :capabilities]))
        previous (when previous-package-id
                   (packages/verify! store previous-package-id (:id worker)))
        old-capabilities (set (get-in previous [:manifest :capabilities]))
        preserves? (or (= :rollback (:mode binding)) (set/subset? old-capabilities capabilities))
        suite (tasks/call registry contract :cases capabilities)
        suite (conj suite (assoc (first suite) :id "repeatability"))
        composition {:case-id "composition" :passed? (nil? preflight-error)
                     :error/type preflight-error}
        preservation {:case-id "preserve-capabilities" :passed? preserves?
                      :error/type (when-not preserves? :evaluation/capability-loss)}
        inputs (mapv :id suite)
        expected-ids (into ["composition" "preserve-capabilities"] inputs)
        observations
        (if (and (:passed? composition) preserves?)
          (loop [remaining suite observations [composition preservation]]
            (if-let [{:keys [id input expected]} (first remaining)]
              (do
                (driver/check-context! context)
                (let [observation
                      (try
                        (let [result (worker/invoke! worker store package-id input
                                                     (assoc context :request/id (str (:request/id command) "/case/" id)))
                              passed? (tasks/call registry contract :equivalent expected (:value result))]
                          {:case-id id :passed? passed? :elapsed-ms (:elapsed-ms result)
                           :error/type (when-not passed? :evaluation/unexpected-result)})
                        (catch Exception e
                          (cond-> {:case-id id :passed? false :error/type (:error/type (ex-data e))}
                            (:diagnostic (ex-data e)) (assoc :diagnostic (:diagnostic (ex-data e))))))]
                  (driver/check-context! context)
                  (if (:passed? observation)
                    (recur (rest remaining) (conj observations observation))
                    (conj observations observation))))
              observations))
          [composition preservation])
        result (assessment/assess expected-ids observations)
        added-capabilities (set/difference capabilities old-capabilities)
        ;; A recorded witness distinguishes a capability extension from merely
        ;; installing another package with the same declaration.
        benefit
        (when (and previous (= :install (:mode binding)) (seq added-capabilities) (= :accept (:decision result)))
          (when-let [witness (tasks/call registry contract :witness suite old-capabilities added-capabilities)]
            (try
              (let [old (worker/invoke! worker store previous-package-id (:baseline-input witness)
                                        (assoc context :request/id (str (:request/id command) "/baseline")))]
                {:case-id (:id witness) :old-satisfies? (tasks/call registry contract :equivalent (:expected witness) (:value old))})
              (catch Exception e {:case-id (:id witness) :old-satisfies? false
                                  :old-error (:error/type (ex-data e))}))))
        result (if (and previous (= :install (:mode binding)) (seq added-capabilities) (= :accept (:decision result))
                         (not (false? (:old-satisfies? benefit))))
                 (assoc result :decision :reject :failures [{:case-id "benefit" :error/type :evaluation/no-benefit}])
                 result)
        record (merge {:format 1 :id id :binding binding :observations observations
                       :expected-case-ids expected-ids :benefit benefit} result)]
    (driver/check-context! context)
    (store/put-record! store :evaluations id record)))
