(ns ca.jhuo.harness.effect-tool
  "Pure step protocol. A worker proposes effects; only host adapters execute them."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.pure-tool :as pure-tool]
            [ca.jhuo.harness.schema :as schema]))

(def policy-id "effect-tool-v1")
(def validation-level "protocol-and-author-traces")

(def authoring
  (merge (select-keys pure-tool/authoring [:schema-keywords :schema-rules])
         {:kind "effect-tool" :format 1 :entry "plugin/step"
          :manifest-schema contracts/effect-tool-manifest-schema
          :input "step receives {:input original-arguments :results [{:tool name :arguments object :result value} ...]}. JSON object keys become Clojure keywords."
          :output "Exactly {:type \"call\" :tool declared-name :arguments object}, or {:type \"done\" :output value} satisfying output-schema."
          :examples "1–16 objects with input, effects and output. effects is an ordered vector of {tool, arguments, result}. Validation feeds these mock results to the isolated worker; it never executes effects."
          :execution "Declare effects required by this package. They must be granted by the host. Each step runs in a new isolated process with no direct I/O. Completed effects are durable and reused after restart. Unknown command/HTTP outcomes stop execution."
          :source-template "(ns plugin)\n(defn step [{:keys [input results]}]\n  (if (empty? results)\n    {:type \"call\" :tool \"read\" :arguments input}\n    {:type \"done\" :output (:result (last results))}))\n"
          :validation-level validation-level
          :acceptance "Protocol, composition and author traces only; independent task correctness requires task acceptance."
          :limits (select-keys contracts/limits [:source-bytes :package-record-bytes :worker-input-bytes
                                                :worker-output-bytes :worker-timeout-ms :max-effect-steps])}))

(defn contract [manifest]
  (let [m (schema/json-value manifest)
        input (get m "input-schema") output (get m "output-schema")
        effects (get m "effects") examples (get m "examples")]
    {:id policy-id :kind "effect-tool" :entry "plugin/step" :policy-id policy-id
     :validation-level validation-level :effects effects
     :suite-id (str "author-traces-" (files/digest [input output effects examples]))
     :schemas {:tool-input input :tool-output output
               :worker-input (contracts/object-schema
                              {:input input :results {:type "array" :maxItems (:max-effect-steps contracts/limits)
                                                       :items {:type "object"}}} [:input :results])
               :worker-output {:type "object"}}
     :examples (mapv (fn [i example] {:id (str "author-trace-" (inc i))
                                      :input (get example "input") :effects (get example "effects")
                                      :expected (get example "output")}) (range) examples)}))

(defn input! [contract input]
  (schema/validate! (get-in contract [:schemas :worker-input]) input)
  (doseq [result (get (schema/json-value input) "results")]
    (when-not (and (= #{"tool" "arguments" "result"} (set (keys result)))
                   (contains? (set (:effects contract)) (get result "tool"))
                   (map? (get result "arguments")))
      (throw (ex-info "Invalid effect history" {:error/type :effect/history}))))
  input)

(defn decision! [contract value]
  (let [v (schema/json-value value)]
    (when-not (and (map? v)
                   (case (get v "type")
                     "call" (and (= #{"type" "tool" "arguments"} (set (keys v)))
                                  (contains? (set (:effects contract)) (get v "tool"))
                                  (map? (get v "arguments")))
                     "done" (= #{"type" "output"} (set (keys v)))
                     false))
      (throw (ex-info "Invalid effect decision" {:error/type :effect/decision})))
    (when (= "done" (get v "type"))
      (schema/validate! (get-in contract [:schemas :tool-output]) (get v "output"))))
  value)
