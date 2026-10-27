(ns ca.jhuo.harness.pure-tool-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.pure-tool-fixture :as fixture]
            [ca.jhuo.harness.pure-tool-test :refer [tool-manifest tool-source]]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir manifest error-data]]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]))

(defn- operate [host session arguments]
  (let [result (app/operate! host session arguments)]
    (is (= :completed (:status result)) (pr-str (:result result)))
    (is (zero? (get-in result [:state :model-requests])))
    (:result result)))

(defn- candidate! [host session manifest source]
  (let [saved (operate host (str session "-save") {:action "save_package" :manifest manifest :source source})
        package-id (:package-id saved)
        check (operate host (str session "-validate")
                       {:action "validate_package" :package-id package-id
                        :expected-revision (:revision (manager/capture! host))})]
    {:package-id package-id :check check}))

(defn- install! [host session {:keys [package-id check]}]
  (is (= :accept (:decision check)) (pr-str check))
  (operate host session {:action "install_package" :package-id package-id :evaluation-id (:id check)
                         :expected-revision (:revision (manager/capture! host))}))

(defn- installed [host]
  (into {} (map (juxt :plugin-id :package-id)) (:packages (store/active-installation (:store host)))))

(deftest generic-tool-coexists-with-checkers-and-reuses-after-local-rollback-in-new-jvm
  (let [directory (temp-dir) host (fixture/open! directory)]
    (try
      (let [info (manager/inspect host (manager/capture! host) "authoring" "sum_values")
            initial (manager/capture! host)
            one (candidate! host "v1" tool-manifest tool-source)]
        (is (= "pure-tool" (get-in info [:contract :kind])))
        (is (not-any? #(= "sum_values" (:tool-name %)) (:tasks info)))
        (is (= "protocol-and-author-examples" (get-in one [:check :validation-level])))
        (is (false? (get-in one [:check :independent-task-validation])))
        (is (= 4 (get-in one [:check :passed]) (get-in one [:check :total])))
        (let [guard (app/operate! host "capability-guard"
                                  {:action "install_package" :package-id (:package-id one)
                                   :evaluation-id (get-in one [:check :id]) :expected-revision 0}
                                  {:required-capabilities ["direct"]})]
          (is (= :activation/task-capabilities (get-in guard [:result :error :code])))
          (is (= 0 (:revision (manager/capture! host)))))
        (install! host "install-v1" one)
        (is (nil? (get-in initial [:runtime :root :harness/tools "sum_values"])))
        (is (= {:status :completed :value {:total -3 :tag "汉字" :enabled false}}
               (fixture/invoke! host "use-v1" "sum_values"
                                {:values [2 -5] :tag "汉字" :enabled false :paths ["../not-a-file"]})))
        (let [checker-manifest (assoc manifest :plugin-id "checker/config" :tool-name "check_edn_config"
                                     :capabilities ["required-keys"])
              checker (candidate! host "checker" checker-manifest (slurp (io/resource "edn-required.source")))]
          (is (= "trusted-checker-suite" (get-in checker [:check :validation-level])))
          (install! host "install-checker" checker)
          (let [two (candidate! host "v2"
                               (update tool-manifest :examples
                                       #(mapv (fn [example] (update-in example [:output :total] inc)) %))
                               "(ns plugin) (defn invoke [{:keys [values tag enabled]}] {:total (inc (reduce + 0 values)) :tag tag :enabled enabled})")
                pinned (manager/capture! host)]
            (install! host "install-v2" two)
            (is (= (:package-id one) (get-in pinned [:runtime :root :harness/tools "sum_values" :package-id])))
            (is (= 6 (get-in (fixture/invoke! host "use-v2" "sum_values"
                                             {:values [5] :tag "" :enabled true}) [:value :total])))
            (operate host "rollback-v1" {:action "rollback" :plugin-id "tool/sum"
                                         :target-revision 1 :expected-revision 3})
            (is (= {"tool/sum" (:package-id one) "checker/config" (:package-id checker)} (installed host)))
            (is (= 4 (:revision (manager/capture! host))))
            (is (= 5 (get-in (fixture/invoke! host "use-rollback" "sum_values"
                                             {:values [5] :tag "" :enabled true}) [:value :total])))
            (let [downgrade (packages/save! (:store host) (get-in host [:worker :id]) "downgrade"
                                            (assoc tool-manifest :plugin-id "checker/config" :tool-name "check_edn_config")
                                            tool-source)]
              (is (= :package/task-change
                     (:error/type (error-data #(manager/candidate host (store/active-installation (:store host))
                                                                  (:package-id downgrade))))))))))
      (finally (app/close! host)))
    (let [result (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                                     "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                                     "clojure.main" "-m" "ca.jhuo.harness.pure-tool-fixture" (str directory)]
                                :timeout-ms 60000 :output-bytes 1048576})
          value (when (= 0 (:exit result)) (files/decode (:stdout result)))]
      (is (= [:exited 0] ((juxt :status :exit) result)) (:stderr result))
      (is (= {:status :completed :value {:total 5 :tag "新" :enabled false}} (:generic value)))
      (is (= :completed (get-in value [:checker :status])))
      (is (= [] (get-in value [:checker :value :issues])))
      (is (= 4 (:revision value)))
      (is (= 4 (:before value) (:after value))))))

(deftest invalid-generic-packages-never-activate
  (let [host (fixture/open! (temp-dir))]
    (try
      (doseq [[label manifest source code]
              [["collision" (assoc tool-manifest :tool-name "workspace_read") tool-source :fold/conflict]
               ["load" tool-manifest "(ns plugin) (defn invoke [" :worker/candidate-exception]
               ["entry" tool-manifest "(ns plugin) (defn check [x] x)" :worker/candidate-exception]
               ["shape" tool-manifest "(ns plugin) (defn invoke [_] {:total \"3\" :tag \"a\" :enabled false})" :schema/invalid]
               ["wrong" tool-manifest "(ns plugin) (defn invoke [{:keys [tag enabled]}] {:total 100 :tag tag :enabled enabled})" :evaluation/unexpected-result]]]
        (testing label
          (let [{:keys [package-id check]} (candidate! host label manifest source)]
            (is (= :reject (:decision check)) (pr-str check))
            (is (= code (get-in check [:failures 0 :error/type])) (pr-str check))
            (let [result (app/operate! host (str label "-install")
                                      {:action "install_package" :package-id package-id :evaluation-id (:id check)
                                       :expected-revision 0})]
              (is (= :activation/evaluation-mismatch (get-in result [:result :error :code]))))
            (is (= 0 (:revision (manager/capture! host)))))))
      (finally (app/close! host)))))
