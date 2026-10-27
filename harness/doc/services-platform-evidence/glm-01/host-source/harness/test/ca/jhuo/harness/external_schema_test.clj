(ns ca.jhuo.harness.external-schema-test
  (:require [ca.jhuo.harness.external-schema :as schema]
            [ca.jhuo.harness.support :refer [error-data]]
            [clojure.test :refer [deftest is]]))

(deftest schemas-preserve-composition-references-and-conditional-constraints
  (let [contract {:type "object" :$defs {:positive {:type "integer" :minimum 1}}
                  :properties {:kind {:enum ["number" "text"]}
                               :value {:oneOf [{:$ref "#/$defs/positive"} {:type "string" :pattern "^[a-z]+$"}]}}
                  :required ["kind" "value"] :additionalProperties false
                  :if {:properties {:kind {:const "number"}}}
                  :then {:properties {:value {:type "integer"}}}
                  :else {:properties {:value {:type "string"}}}}
        compiled (schema/compile! contract)]
    (doseq [value [{:kind "number" :value 1} {:kind "text" :value "abc"}]]
      (is (= value (schema/validate! compiled value))))
    (doseq [value [{:kind "number" :value 0} {:kind "number" :value "abc"}
                   {:kind "text" :value "a1"} {:kind "text" :value 2}
                   {:kind "text" :value "abc" :extra true} {:value 1}]]
      (is (= :service/schema-invalid (:error/type (error-data #(schema/validate! compiled value))))))
    (is (= contract (:schema compiled)))))

(deftest untrusted-schemas-cannot-fetch-resources-recurse-or-use-backtracking-regex
  (doseq [[contract code]
          [[{:$ref "https://127.0.0.1:1/private"} :service/schema-reference]
           [{:$ref "classpath:private.edn"} :service/schema-reference]
           [{:$ref "#"} :service/schema-cycle]
           [{:type "object" :properties {:self {:$ref "#"}}} :service/schema-cycle]
           [{:$dynamicRef "#node"} :service/schema-unsupported]
           [{:type "string" :pattern "(a)\\1"} :service/schema-pattern]
           [{:$schema "https://example.invalid/custom"} :service/schema-dialect]]]
    (is (= code (:error/type (error-data #(schema/compile! contract))))))
  (is (= false (schema/validate! (schema/compile! true) false)))
  (is (= :service/schema-invalid (:error/type (error-data #(schema/validate! (schema/compile! false) {}))))))
