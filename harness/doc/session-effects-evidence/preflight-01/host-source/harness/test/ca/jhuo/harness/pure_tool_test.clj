(ns ca.jhuo.harness.pure-tool-test
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.support :refer [temp-dir error-data manifest]]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files LinkOption]))

(def tool-manifest
  {:format 1 :plugin-id "tool/sum" :kind "pure-tool" :tool-name "sum_values"
   :description "Sum supplied values while preserving metadata." :entry "plugin/invoke"
   :input-schema (contracts/object-schema
                  {:values {:type "array" :items {:type "integer"}}
                   :tag {:type "string"} :enabled {:type "boolean"}
                   :paths {:type "array" :items {:type "string"}}} [:values :tag :enabled])
   :output-schema (contracts/object-schema
                   {:total {:type "integer"} :tag {:type "string"} :enabled {:type "boolean"}}
                   [:total :tag :enabled])
   :examples [{:input {:values [1 2] :tag "a" :enabled false}
               :output {:total 3 :tag "a" :enabled false}}
              {:input {:values [] :tag "" :enabled true}
               :output {:total 0 :tag "" :enabled true}}]})

(def tool-source
  "(ns plugin) (defn invoke [{:keys [values tag enabled]}] {:total (reduce + 0 values) :tag tag :enabled enabled})")

(deftest generic-contract-is-self-describing-and-does-not-register-trusted-tasks
  (let [registry (seed/task-registry) descriptor (tasks/resolve! registry tool-manifest)
        schemas (tasks/schemas registry descriptor nil)]
    (is (nil? (get-in registry [:contracts "sum_values"])))
    (is (= "pure-tool-v1" (:id descriptor)))
    (is (= "protocol-and-author-examples" (:validation-level descriptor)))
    (is (= (schema/json-value (:input-schema tool-manifest)) (:tool-input schemas) (:worker-input schemas)))
    (is (not= (:suite-id descriptor)
              (:suite-id (tasks/resolve! registry (assoc-in tool-manifest [:examples 0 :output :total] 8)))))
    (is (= :package/reserved-tool
           (:error/type (error-data #(tasks/resolve! registry (assoc tool-manifest :tool-name "check_edn_config"))))))))

(deftest generic-manifests-enforce-kind-specific-data-contracts
  (doseq [[label value code]
          [["missing examples" (dissoc tool-manifest :examples) :schema/invalid]
           ["empty examples" (assoc tool-manifest :examples []) :schema/invalid]
           ["too many examples" (assoc tool-manifest :examples (vec (repeat 17 (first (:examples tool-manifest))))) :schema/invalid]
           ["missing expected value" (update-in tool-manifest [:examples 0] dissoc :output) :package/manifest]
           ["extra example fields" (assoc-in tool-manifest [:examples 0 :score] true) :package/manifest]
           ["invalid example input" (assoc-in tool-manifest [:examples 0 :input :values] "3") :schema/invalid]
           ["invalid expected type" (assoc-in tool-manifest [:examples 0 :output :total] false) :schema/invalid]
           ["unsupported schema" (assoc-in tool-manifest [:input-schema :oneOf] []) :schema/unsupported]
           ["nested unsupported schema" (assoc-in tool-manifest [:output-schema :properties :tag :pattern] "a") :schema/unsupported]
           ["nonobject arguments" (assoc tool-manifest :input-schema {:type "array"}) :package/manifest]
           ["wrong entry" (assoc tool-manifest :entry "plugin/check") :package/manifest]
           ["trusted capabilities" (assoc tool-manifest :capabilities ["direct"]) :schema/invalid]
           ["checker cannot change entry" (assoc manifest :entry "plugin/invoke") :package/manifest]
           ["checker cannot set schema" (assoc manifest :input-schema {:type "object"}) :schema/invalid]
           ["checker still requires capabilities" (dissoc manifest :capabilities) :schema/invalid]]]
    (testing label (is (= code (:error/type (error-data #(contracts/validate-manifest! value)))))))
  (doseq [[output expected] [[{:type "null"} nil] [{:type "boolean"} false]
                             [{:type "array" :items {:type "integer"}} [0 -1]]]]
    (is (map? (contracts/validate-manifest!
               (assoc tool-manifest :output-schema output
                      :examples [{:input {:values [] :tag "" :enabled false} :output expected}]))))))

(deftest package-size-is-checked-before-publishing-immutable-artifacts
  (with-open [s (store/open! (temp-dir))]
    (let [huge (assoc-in tool-manifest [:examples 0 :input :tag] (apply str (repeat 70000 "x")))
          id (str "pkg-" (files/sha256 "large"))]
      (is (= :package/manifest-size
             (:error/type (error-data #(packages/save! s "worker" "large" huge tool-source)))))
      (is (empty? (store/records s :packages)))
      (is (not (Files/exists (packages/directory s id) (make-array LinkOption 0)))))))
