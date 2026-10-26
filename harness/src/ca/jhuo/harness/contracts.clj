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
   :model-input-bytes 4194304 :model-output-bytes 8388608 :source-bytes 262144})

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

(def manifest-schema
  (object-schema
   {:format {:type "integer" :enum [1]}
    :plugin-id {:type "string" :minLength 1 :maxLength 100}
    :kind {:type "string" :enum ["pure-checker"]}
    :tool-name {:type "string" :minLength 1 :maxLength 100}
    :description {:type "string" :minLength 1 :maxLength 2000}
    :entry {:type "string" :enum ["plugin/check"]}
    :capabilities {:type "array" :items {:type "string" :minLength 1 :maxLength 100}
                   :minItems 1 :maxItems 16}}
   [:format :plugin-id :kind :tool-name :description :entry :capabilities]))

(defn validate-manifest! [manifest]
  (schema/validate! manifest-schema manifest)
  (let [m (schema/json-value manifest)
        capabilities (get m "capabilities")]
    (when-not (and (re-matches #"[a-zA-Z0-9][a-zA-Z0-9._/-]{0,99}" (get m "plugin-id"))
                   (re-matches #"[a-zA-Z][a-zA-Z0-9_]{0,99}" (get m "tool-name"))
                   (= (count capabilities) (count (distinct capabilities))))
      (throw (ex-info "Invalid package identity or capability set"
                      {:error/type :package/manifest}))))
  manifest)
