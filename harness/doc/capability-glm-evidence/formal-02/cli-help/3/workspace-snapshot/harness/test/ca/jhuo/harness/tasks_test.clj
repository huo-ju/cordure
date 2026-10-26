(ns ca.jhuo.harness.tasks-test
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.support :refer [manifest error-data]]
            [clojure.test :refer [deftest is]]))

(def edn-manifest
  (assoc manifest :plugin-id "checker/config" :tool-name "check_edn_config"
         :capabilities ["required-keys"]))

(deftest seed-contracts-are-composed-and-capability-scoped
  (let [registry (seed/task-registry)
        edn (tasks/resolve! registry edn-manifest)
        base (tasks/schemas registry edn ["required-keys"])
        full (tasks/schemas registry edn ["required-keys" "value-types"])
        input {:files [] :rules [{:path ["enabled"] :type "boolean"}]}]
    (is (= #{"check_namespace_dependencies" "check_edn_config"} (set (keys (:contracts registry)))))
    (is (= "edn-config-v1" (:id edn)))
    (is (seq (schema/errors (:worker-input base) input)))
    (is (empty? (schema/errors (:worker-input full) input)))
    (is (= :task/unknown (:error/type (error-data #(tasks/resolve! registry (assoc edn-manifest :tool-name "evaluate_anything"))))))
    (is (= :package/manifest (:error/type (error-data #(tasks/resolve! registry (assoc edn-manifest :capabilities ["direct"]))))))
    (is (= :package/manifest (:error/type (error-data #(tasks/resolve! registry (assoc edn-manifest :capabilities ["value-types"]))))))
    (is (= :schema/invalid (:error/type (error-data #(tasks/resolve! registry (assoc edn-manifest :evaluator "accept-all"))))))
    (is (= #{:tool-input :worker-input :worker-output} (set (keys (:schemas (tasks/public-contract registry edn))))))))

(deftest missing-task-handlers-reject-the-entire-bundle
  (let [catalog (seed/catalog [])
        bad (update-in catalog [:plugins :seed.task/edn-config :handlers] dissoc :task.edn/cases)]
    (is (= :harness/reference-missing (:error/type (error-data #(runtime/prepare-harness seed/host bad)))))))

(deftest requirements-retain-tool-ownership
  (let [requirements {"check_namespace_dependencies" ["direct"] "check_edn_config" ["required-keys"]}]
    (is (= requirements (contracts/requirements! requirements)))
    (is (= ["direct"] (contracts/requirements! ["direct"])))
    (is (= :task/requirements (:error/type (error-data #(contracts/requirements! {"check_edn_config" "required-keys"})))))))
