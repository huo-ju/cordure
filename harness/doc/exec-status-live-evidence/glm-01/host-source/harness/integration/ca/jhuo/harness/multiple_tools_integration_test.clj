(ns ca.jhuo.harness.multiple-tools-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.p3-demo :as demo]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir manifest error-data]]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(def edn-manifest
  (assoc manifest :plugin-id "checker/config" :tool-name "check_edn_config"
         :description "Check EDN configuration." :capabilities ["required-keys"]))

(defn- operate [host session arguments]
  (let [result (app/operate! host session arguments)]
    (is (= :completed (:status result)) (pr-str (:result result)))
    (is (zero? (get-in result [:state :model-requests])))
    (:result result)))

(defn- install [host session manifest fixture]
  (let [saved (operate host (str session "-save") {:action "save_package" :manifest manifest
                                                 :source (slurp (io/resource fixture))})
        package-id (:package-id saved)
        revision (:revision (manager/capture! host))
        check (operate host (str session "-validate") {:action "validate_package" :package-id package-id
                                                       :expected-revision revision})]
    (is (= :accept (:decision check)) (pr-str check))
    (is (= (:passed check) (:total check)))
    (operate host (str session "-install") {:action "install_package" :package-id package-id
                                            :evaluation-id (:id check) :expected-revision revision})
    {:package-id package-id :evaluation check}))

(defn- installed [host]
  (into {} (map (juxt :plugin-id :package-id)) (:packages (store/active-installation (:store host)))))

(defn- check-both [host session typed? transitive?]
  (let [result (app/run-task! host session (str "Check both " (if typed? "typed" "required") " "
                                              (if transitive? "transitive" "direct")))
        values (files/decode (:reply result))]
    (is (= :completed (:status result)))
    (is (= 2 (get-in result [:state :model-requests])))
    (is (= (if transitive? 2 1) (count (get-in values ["check_namespace_dependencies" :violations]))))
    (is (= (if typed? [{:file "config.edn" :path ["enabled"] :code "type-mismatch"}] [])
           (get-in values ["check_edn_config" :issues])))
    (is (not-any? #(= :package/saved (:event/type %)) (store/events (:store host) session)))))

(deftest two-tools-upgrade-independently-roll-back-locally-and-restart
  (let [directory (temp-dir) host (demo/open-demo! directory)
        final-packages (atom nil)]
    (try
      (let [dep1 (install host "dependencies-v1" manifest "checker-direct.clj")
            edn1 (install host "edn-v1" edn-manifest "edn-required.source")
            tools (manager/inspect host (manager/capture! host) "runtime")]
        (is (= 2 (:revision (manager/capture! host))))
        (is (= 5 (count (:tools tools))))
        (is (= "edn-config-v1" (get-in tools [:tools "check_edn_config" :contract-id])))
        (check-both host "both-baseline" false false)
        (let [old-bundle (manager/capture! host)
              edn2 (install host "edn-v2" (assoc edn-manifest :capabilities ["required-keys" "value-types"]) "edn-types.source")]
          (is (= (:package-id dep1) (get (installed host) "checker/dependencies")))
          (is (false? (get-in edn2 [:evaluation :benefit :old-satisfies?])))
          (is (= ["any"] (get-in old-bundle [:runtime :root :harness/tools "check_edn_config" :input-schema
                                              :properties :rules :items :properties :type :enum])))
          (check-both host "both-edn-upgraded" true false)
          (let [dep2 (install host "dependencies-v2" (assoc manifest :capabilities ["direct" "transitive"])
                               "checker-transitive.clj")
                before (installed host)
                ambiguous (app/operate! host "ambiguous-rollback" {:action "rollback" :target-revision 2 :expected-revision 4})
                guard (app/operate! host "guarded-rollback"
                                    {:action "rollback" :plugin-id "checker/config" :target-revision 2 :expected-revision 4}
                                    {:required-capabilities {"check_edn_config" ["value-types"]}})]
            (is (= (:package-id edn2) (get before "checker/config")))
            (is (= :rollback/plugin-required (get-in ambiguous [:result :error :code])))
            (is (= :activation/task-capabilities (get-in guard [:result :error :code])))
            (is (= before (installed host)))
            (check-both host "both-upgraded" true true)
            ;; The historical target predates the dependency upgrade. Only EDN
            ;; is restored, while the current dependency artifact stays pinned.
            (let [result (app/operate! host "local-rollback"
                                       {:action "rollback" :plugin-id "checker/config" :target-revision 2 :expected-revision 4}
                                       {:required-capabilities {"check_namespace_dependencies" ["transitive"]
                                                                "check_edn_config" ["required-keys"]}})]
              (is (= :completed (:status result)) (pr-str (:result result)))
              (is (= 0 (get-in result [:state :model-requests])))
              (is (= 2 (count (:turns result))))
              (is (= {"checker/config" (:package-id edn1) "checker/dependencies" (:package-id dep2)} (installed host)))
              (is (= 5 (:revision (manager/capture! host))))
              (is (= :rollback (:reason (store/active-installation (:store host)))))
              (check-both host "both-after-rollback" false true)
              (reset! final-packages (installed host))))))
      (let [wrong (packages/save! (:store host) (get-in host [:worker :id]) "retarget"
                                  (assoc edn-manifest :plugin-id "checker/dependencies")
                                  (slurp (io/resource "edn-required.source")))]
        (is (= :package/task-change
               (:error/type (error-data #(manager/candidate host (store/active-installation (:store host)) (:package-id wrong)))))))
      (is (= :snapshot/path (:error/type (error-data #(manager/workspace-files host ["config.edn"] [".clj"])))))
      (finally (app/close! host)))
    (let [result (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                                     "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                                     "clojure.main" "-m" "ca.jhuo.harness.p3-demo" (str directory) "reuse"]
                                :timeout-ms 60000 :output-bytes 1048576})
          value (when (= 0 (:exit result)) (files/decode (:stdout result)))]
      (is (= [:exited 0] ((juxt :status :exit) result)) (:stderr result))
      (is (= :completed (:status value)))
      (is (= 5 (:revision value)))
      (is (= (:packages-before value) (:packages-after value)))
      (is (= 2 (count (get-in value [:values "check_namespace_dependencies" :violations]))))
      (is (= [] (get-in value [:values "check_edn_config" :issues]))))
    (let [host (demo/open-demo! directory)]
      (try (is (= @final-packages (installed host))) (finally (app/close! host))))))
