(ns ca.jhuo.harness.contracts
  "Task-neutral package envelopes, worker limits and data schema helpers."
  (:require [ca.jhuo.harness.schema :as schema]))

(def management-action-required
  {"check_source" [:action :entry :source]
   "save_package" [:action :manifest :source]
   "validate_package" [:action :package-id :expected-revision]
   "install_package" [:action :package-id :evaluation-id :expected-revision]
   "inspect_package" [:action :package-id]
   "uninstall" [:action :plugin-id :expected-revision]
   "rollback" [:action :target-revision :expected-revision]})

(def format-version 1)
(def policy-id "pure-checker-v3")
(def limits
  ;; Explicit nil disables max-candidates, max-model-requests, task-timeout-ms
  ;; or model-timeout-ms. Cancellation and execution containment still apply.
  {:max-candidates 3 :max-model-requests 30 :max-tool-calls-per-step 8
   :task-timeout-ms 600000 :model-timeout-ms 60000 :worker-timeout-ms 15000
   :worker-memory-bytes 536870912 :worker-tasks 96 :worker-cpu-percent 100
   :worker-input-bytes 4194304 :worker-output-bytes 1048576
   :model-input-bytes 4194304 :model-output-bytes 8388608 :source-bytes 262144
   :model-stream-bytes 67108864
   :package-record-bytes 65536 :max-effect-steps 32})

(def effect-tools #{"read" "glob" "grep" "write" "edit" "exec" "exec_output" "http_request"})

(def task-budget-keys #{:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms})

(defn task-budgets?
  "Task budgets may be disabled with nil; execution containment is not adjustable here."
  [budgets]
  (and (map? budgets)
       (every? task-budget-keys (keys budgets))
       (every? #(or (nil? %) (and (integer? %) (<= 1 % 1000000000000))) (vals budgets))))

(defn object-schema [properties required]
  {:type "object" :properties properties :required (mapv name required)
   :additionalProperties false})

(def text-schema {:type "string"})
(def file-schema (object-schema {:path text-schema :content text-schema} [:path :content]))

(defn requirements!
  "Accept legacy candidate requirements or requirements scoped by tool name."
  [value]
  (let [value (or value [])
        capabilities? #(and (vector? %) (every? string? %))]
    (when-not (or (capabilities? value)
                  (and (map? value) (every? string? (keys value))
                       (every? capabilities? (vals value))))
      (throw (ex-info "Invalid task capability requirements" {:error/type :task/requirements})))
    value))
(def worker-diagnostic-schema
  (object-schema
   {:phase {:type "string" :enum ["load" "invoke"]}
    :causes {:type "array" :minItems 1 :maxItems 3
             :items (object-schema
                     {:class {:type "string" :maxLength 200}
                      :message {:type "string" :maxLength 768}
                      :line {:type "integer" :minimum 0}
                      :column {:type "integer" :minimum 0}}
                     [:class :message])}}
   [:phase :causes]))

(def manifest-properties
   {:format {:type "integer" :enum [1]}
    :plugin-id {:type "string" :minLength 1 :maxLength 100}
    :kind {:type "string" :enum ["pure-checker" "pure-tool" "effect-tool"]}
    :tool-name {:type "string" :minLength 1 :maxLength 100}
    :description {:type "string" :minLength 1 :maxLength 2000}
    :entry {:type "string" :enum ["plugin/check" "plugin/invoke" "plugin/step"]}
    :capabilities {:type "array" :items {:type "string" :minLength 1 :maxLength 100}
                   :minItems 1 :maxItems 16}
    :input-schema {:type "object"}
    :output-schema {:type "object"}
    :effects {:type "array" :minItems 1 :maxItems 8
              :items {:type "string" :enum (vec (sort effect-tools))}}
    :examples {:type "array" :minItems 1 :maxItems 16 :items {:type "object"}}})

(def manifest-required [:format :plugin-id :kind :tool-name :description :entry])
(def manifest-schema (object-schema manifest-properties manifest-required))
(def checker-manifest-schema
  (object-schema (dissoc manifest-properties :input-schema :output-schema :examples :effects)
                 (conj manifest-required :capabilities)))
(def pure-tool-manifest-schema
  (object-schema (dissoc manifest-properties :capabilities :effects)
                 (into manifest-required [:input-schema :output-schema :examples])))
(def effect-tool-manifest-schema
  (object-schema (dissoc manifest-properties :capabilities)
                 (into manifest-required [:input-schema :output-schema :effects :examples])))

(defn- manifest-problems! [message problems]
  (when-let [problems (seq problems)]
    (throw (ex-info message {:error/type :package/manifest :problems (vec (take 20 problems))}))))

(defn- field-problems [value required path]
  (if-not (map? value)
    [{:path path :code :type :expected "object"}]
    (concat
     (for [field required :when (not (contains? value field))]
       {:path (conj path field) :code :required})
     (for [field (sort (keys value)) :when (not (contains? (set required) field))]
       {:path (conj path field) :code :additional-property}))))

(defn- trace-problems [trace effects path]
  (cond
    (not (vector? trace)) [{:path path :code :type :expected "array"}]
    (> (count trace) (:max-effect-steps limits))
    [{:path path :code :maxItems :limit (:max-effect-steps limits)}]
    :else
    (mapcat (fn [index step]
              (let [path (conj path index)]
                (concat
                 (field-problems step ["tool" "arguments" "result"] path)
                 (when (map? step)
                   (concat
                    (when (and (contains? step "tool") (not (contains? (set effects) (get step "tool"))))
                      [{:path (conj path "tool") :code :enum :expected effects}])
                    (when (and (contains? step "arguments") (not (map? (get step "arguments"))))
                      [{:path (conj path "arguments") :code :type :expected "object"}]))))))
            (range) trace)))

(defn- validate-example-value! [contract value path]
  (when-let [problems (seq (schema/errors contract value))]
    (throw (ex-info "Author example does not satisfy schema"
                    {:error/type :schema/invalid
                     :problems (mapv #(update % :path (partial into path)) (take 20 problems))}))))

(defn validate-manifest! [manifest]
  (schema/validate! manifest-schema manifest)
  (let [m (schema/json-value manifest)
        capabilities (get m "capabilities")]
    (manifest-problems!
     "Invalid package identity or capability set"
     (concat
      (when-not (re-matches #"[a-zA-Z0-9][a-zA-Z0-9._/-]{0,99}" (get m "plugin-id"))
        [{:path ["plugin-id"] :code :pattern :expected "[a-zA-Z0-9][a-zA-Z0-9._/-]{0,99}"}])
      (when-not (re-matches #"[a-zA-Z][a-zA-Z0-9_]{0,99}" (get m "tool-name"))
        [{:path ["tool-name"] :code :pattern :expected "[a-zA-Z][a-zA-Z0-9_]{0,99}"}])
      (when-not (= (count capabilities) (count (distinct capabilities)))
        [{:path ["capabilities"] :code :uniqueItems}])))
    (case (get m "kind")
      "pure-checker"
      (do (schema/validate! checker-manifest-schema m)
          (manifest-problems! "Checker entry must be plugin/check"
                              (when-not (= "plugin/check" (get m "entry"))
                                [{:path ["entry"] :code :const :expected "plugin/check"}])))
      ("pure-tool" "effect-tool")
      (let [input (get m "input-schema") output (get m "output-schema")
            effect? (= "effect-tool" (get m "kind"))
            effects (get m "effects")]
        (schema/validate! (if effect? effect-tool-manifest-schema pure-tool-manifest-schema) m)
        (manifest-problems! "Tool entry does not match its kind"
                            (when-not (= (if effect? "plugin/step" "plugin/invoke") (get m "entry"))
                              [{:path ["entry"] :code :const :expected (if effect? "plugin/step" "plugin/invoke")}]))
        (manifest-problems! "Effect declarations must be unique"
                            (when-not (= (count effects) (count (distinct effects)))
                              [{:path ["effects"] :code :uniqueItems}]))
        (schema/assert-schema! input)
        (schema/assert-schema! output)
        (manifest-problems! "Tool arguments must be a JSON object"
                            (when-not (= "object" (get input "type"))
                              [{:path ["input-schema" "type"] :code :const :expected "object"}]))
        (manifest-problems!
         "Author example fields do not match the tool kind"
         (mapcat (fn [index example]
                   (field-problems example (if effect? ["input" "effects" "output"] ["input" "output"])
                                   ["examples" index]))
                 (range) (get m "examples")))
        (when effect?
          (manifest-problems!
           "Invalid author effect trace"
           (mapcat (fn [index example] (trace-problems (get example "effects") effects ["examples" index "effects"]))
                   (range) (get m "examples"))))
        (doseq [[index example] (map-indexed vector (get m "examples"))]
          (validate-example-value! input (get example "input") ["examples" index "input"])
          (validate-example-value! output (get example "output") ["examples" index "output"])))))
  manifest)
