(ns ca.jhuo.harness.evaluator
  "Host-owned evaluation. Candidates supply results, never scores or acceptance."
  (:require [ca.jhuo.harness.assessment :as assessment]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.worker :as worker]
            [clojure.set :as set]))

(defn- value-preview [value]
  (let [text (binding [*print-length* 16 *print-level* 8] (pr-str (schema/json-value value)))]
    (subs text 0 (min 1024 (count text)))))

(defn- difference [path expected actual]
  {:path path :code :different-value
   :expected-preview (value-preview expected) :actual-preview (value-preview actual)})

(defn- validate-at! [contract value path]
  (when-let [problems (seq (schema/errors contract value))]
    (throw (ex-info "Author trace value does not satisfy the host tool schema"
                    {:error/type :schema/invalid
                     :problems (mapv #(update % :path (partial into path)) (take 20 problems))}))))

(defn- exception-observation [id error]
  (let [data (ex-data error)]
    (cond-> {:case-id id :passed? false :error/type (:error/type data)}
      (:diagnostic data) (assoc :diagnostic (:diagnostic data))
      (seq (:problems data)) (assoc :problems (vec (take 20 (:problems data)))))))

(defn- evaluate-checker!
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
                        (catch Exception e (exception-observation id e)))]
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
                       :validation-level "trusted-checker-suite"
                       :expected-case-ids expected-ids :benefit benefit} result)]
    (driver/check-context! context)
    (store/put-record! store :evaluations id record)))

(defn- trace!
  "Replay author data through the isolated worker. Never dispatch host adapters."
  [{:keys [store worker binding effect-tools]} context {:keys [input effects]}]
  (loop [results [] remaining effects elapsed-ms 0]
    (driver/check-context! context)
    (let [result (worker/invoke! worker store (:package-id binding) {:input input :results results}
                                 (update context :request/id str "/step/" (count results)))
          decision (schema/json-value (:value result))
          elapsed-ms (+ elapsed-ms (:elapsed-ms result))]
      (if-let [effect (first remaining)]
        (let [tool (get effect "tool") descriptor (get effect-tools tool)
              mock (get effect "result") path ["effects" (count results)]
              expected {"type" "call" "tool" tool "arguments" (get effect "arguments")}]
          (when-not (and descriptor
                         (= expected decision))
            (throw (ex-info "Worker call differs from author trace"
                            {:error/type :evaluation/effect-trace
                             :problems [(difference path expected decision)]})))
          (validate-at! (:input-schema descriptor) (get effect "arguments") (conj path "arguments"))
          (if (and (map? mock) (contains? mock "error"))
            (validate-at! (contracts/object-schema
                           {:error (contracts/object-schema {:code contracts/text-schema :details {:type "object"}}
                                                            [:code :details])} [:error]) mock (conj path "result"))
            (validate-at! (:output-schema descriptor) mock (conj path "result")))
          (recur (conj results effect) (rest remaining) elapsed-ms))
        (do
          (when-not (= "done" (get decision "type"))
            (throw (ex-info "Worker did not finish the author trace"
                            {:error/type :evaluation/effect-trace
                             :problems [(difference ["effects" (count results)] {"type" "done"} decision)]})))
          {:value (get decision "output") :elapsed-ms elapsed-ms})))))

(defn- evaluate-tool!
  [{:keys [store worker binding preflight-error] :as options} command context contract]
  (let [id (str "evaluation-" (files/sha256 (str (:command/id command) "/" (:attempt command))))
        suite (conj (:examples contract) (assoc (first (:examples contract)) :id "repeatability"))
        expected-ids (into ["composition"] (map :id) suite)
        composition {:case-id "composition" :passed? (nil? preflight-error)
                     :error/type preflight-error}
        observations
        (if preflight-error
          [composition]
          (loop [remaining suite observations [composition]]
            (if-let [{:keys [id input expected] :as example} (first remaining)]
              (let [_ (driver/check-context! context)
                    observation
                    (try
                      (let [context (assoc context :request/id (str (:request/id command) "/case/" id))
                            result (if (= "effect-tool" (:kind contract))
                                     (trace! options context example)
                                     (worker/invoke! worker store (:package-id binding) input context))
                            passed? (= (schema/json-value expected) (schema/json-value (:value result)))]
                        (cond-> {:case-id id :passed? passed? :elapsed-ms (:elapsed-ms result)
                                 :error/type (when-not passed? :evaluation/unexpected-result)}
                          (not passed?) (assoc :problems [(difference ["output"] expected (:value result))])))
                      (catch Exception e (exception-observation id e)))]
                (driver/check-context! context)
                (if (:passed? observation)
                  (recur (rest remaining) (conj observations observation))
                  (conj observations observation)))
              observations)))
        record (merge {:format 1 :id id :binding binding :observations observations
                       :expected-case-ids expected-ids :validation-level (:validation-level contract)
                       :independent-task-validation false}
                      (assessment/assess expected-ids observations))]
    (driver/check-context! context)
    (store/put-record! store :evaluations id record)))

(defn evaluate! [{:keys [store worker binding] :as options} command context]
  (let [package (packages/verify! store (:package-id binding) (:id worker))
        contract (tasks/resolve! (:task-registry worker) (:manifest package))]
    (if (#{"pure-tool" "effect-tool"} (:kind contract))
      (evaluate-tool! options command context contract)
      (evaluate-checker! options command context))))
