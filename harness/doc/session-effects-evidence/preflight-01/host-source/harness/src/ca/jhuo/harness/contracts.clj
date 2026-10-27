(ns ca.jhuo.harness.contracts
  "Task-neutral package envelopes, worker limits and data schema helpers."
  (:require [ca.jhuo.harness.schema :as schema]))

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

(defn validate-manifest! [manifest]
  (schema/validate! manifest-schema manifest)
  (let [m (schema/json-value manifest)
        capabilities (get m "capabilities")]
    (when-not (and (re-matches #"[a-zA-Z0-9][a-zA-Z0-9._/-]{0,99}" (get m "plugin-id"))
                   (re-matches #"[a-zA-Z][a-zA-Z0-9_]{0,99}" (get m "tool-name"))
                   (= (count capabilities) (count (distinct capabilities))))
      (throw (ex-info "Invalid package identity or capability set"
                      {:error/type :package/manifest})))
    (case (get m "kind")
      "pure-checker"
      (do (schema/validate! checker-manifest-schema m)
          (when-not (= "plugin/check" (get m "entry"))
            (throw (ex-info "Checker entry must be plugin/check" {:error/type :package/manifest}))))
      ("pure-tool" "effect-tool")
      (let [input (get m "input-schema") output (get m "output-schema")
            effect? (= "effect-tool" (get m "kind"))
            effects (get m "effects")]
        (schema/validate! (if effect? effect-tool-manifest-schema pure-tool-manifest-schema) m)
        (when-not (= (if effect? "plugin/step" "plugin/invoke") (get m "entry"))
          (throw (ex-info "Tool entry does not match its kind" {:error/type :package/manifest})))
        (when-not (= (count effects) (count (distinct effects)))
          (throw (ex-info "Effect declarations must be unique" {:error/type :package/manifest})))
        (schema/assert-schema! input)
        (schema/assert-schema! output)
        (when-not (= "object" (get input "type"))
          (throw (ex-info "Tool arguments must be a JSON object" {:error/type :package/manifest})))
        (doseq [example (get m "examples")]
          (when-not (= (if effect? #{"input" "effects" "output"} #{"input" "output"}) (set (keys example)))
            (throw (ex-info "Author example fields do not match the tool kind"
                            {:error/type :package/manifest})))
          (when effect?
            (let [trace (get example "effects")]
              (when-not (and (vector? trace) (<= (count trace) (:max-effect-steps limits))
                             (every? #(and (map? %) (= #{"tool" "arguments" "result"} (set (keys %)))
                                            (contains? (set effects) (get % "tool"))
                                            (map? (get % "arguments"))) trace))
                (throw (ex-info "Invalid author effect trace" {:error/type :package/manifest})))))
          (schema/validate! input (get example "input"))
          (schema/validate! output (get example "output"))))))
  manifest)
