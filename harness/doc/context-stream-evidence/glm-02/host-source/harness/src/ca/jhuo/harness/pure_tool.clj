(ns ca.jhuo.harness.pure-tool
  "Data contracts for generic tools; declarations never add host handlers."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.schema :as schema]))

(def policy-id "pure-tool-v1")
(def validation-level "protocol-and-author-examples")

(def authoring
  {:kind "pure-tool" :format 1 :entry "plugin/invoke"
   :manifest-schema contracts/pure-tool-manifest-schema
   :input "A JSON object. The worker converts object keys to Clojure keywords; values remain JSON data."
   :output "Any JSON value satisfying output-schema."
   :schema-keywords ["type" "description" "title" "properties" "required" "additionalProperties"
                     "items" "enum" "minimum" "maximum" "minItems" "maxItems" "minLength" "maxLength"]
   :schema-rules "Each schema requires one type. additionalProperties must be boolean. Unsupported keywords are rejected."
   :examples "Provide 1–16 objects with exactly input and output. The host runs them and compares JSON values."
   :source-template "(ns plugin)\n(defn invoke [input] input)\n"
   :validation-level validation-level
   :acceptance "Installation checks protocol, composition and author examples. It does not establish independent task correctness or trusted checker capabilities."
   :execution "Isolated input-to-output worker with no workspace access, host callbacks or nested tools. Read files or execute tests with existing tools and pass their data here."
   :limits (select-keys contracts/limits [:source-bytes :package-record-bytes :worker-input-bytes
                                         :worker-output-bytes :worker-timeout-ms])})

(defn contract [manifest]
  (let [m (schema/json-value manifest)
        input (get m "input-schema") output (get m "output-schema")
        examples (get m "examples")]
    {:id policy-id :kind "pure-tool" :entry "plugin/invoke"
     :policy-id policy-id :validation-level validation-level
     :suite-id (str "author-examples-" (files/digest [input output examples]))
     :schemas {:tool-input input :worker-input input :worker-output output}
     :examples (mapv (fn [i example] {:id (str "author-example-" (inc i))
                                     :input (get example "input") :expected (get example "output")})
                     (range) examples)}))
