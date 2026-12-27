(ns ca.jhuo.harness.host-plugins-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.subagents :as subagents]
            [ca.jhuo.harness.support :refer [error-data manifest temp-dir]]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.tasks.dependencies :as dependencies]
            [clojure.test :refer [deftest is testing]]))

(defn- fragment [id]
  {:plugin/id id :program seed/empty-program :handlers {} :adapters {} :contributions {}})

(defn- model-options [directory]
  {:directory (str (.resolve directory "store"))
   :workspace (str directory)
   :model-build-id "host-plugins-test-v1"
   :model-plugin
   (assoc (fragment :test/model)
          :contributions {:model {:target :harness/models
                                  :value {:key :test :value {:adapter :test/model}}}}
          :adapters {:test/model (fn [{:keys [command]}]
                                   {:type :final
                                    :content (if (= "native middleware" (:system command))
                                               "prepared" "original")})})})

(defn- host-plugins []
  [{:build-id "parent-v1"
    :fragment
    (assoc (fragment :test/parent)
           :scope {:isolate {:test/value :test/shared}
                   :inject {:test/value {:provider :test/value :defaults {:pinned true}}}}
           :program {:components {:test/value {:handler :test/value :provides #{:test/value}}}
                     :wiring {}
                     :entries #{}}
           :handlers {:test/value (constantly :provided)
                      :test/read (fn [{:keys [dependencies service-metadata]}]
                                   [(:test/value dependencies) (:test/value service-metadata)])})}
   {:build-id "child-v1"
    :fragment
    (assoc (fragment :test/child)
           :scope {:parent :test/parent}
           :program {:components {:test/read {:handler :test/read}}
                     :wiring {}
                     :entries #{:test/read}})}
   {:build-id "middleware-v1"
    :fragment
    (assoc (fragment :test/middleware)
           :contributions {:model {:target :harness/middleware
                                   :value {:command/type :model/request
                                           :adapter :test/around :prepare :test/prepare}}}
           :handlers {:test/prepare (constantly {:system "native middleware"})}
           :adapters {:test/around (fn [_ next!]
                                    (update (next!) :content str " and wrapped"))})}])

(deftest trusted-native-plugins-are-pinned-in-a-persistent-host
  (let [options (assoc (model-options (temp-dir)) :host-plugins (host-plugins))
        identities [{:plugin/id :test/parent :build-id "parent-v1"}
                    {:plugin/id :test/child :build-id "child-v1"}
                    {:plugin/id :test/middleware :build-id "middleware-v1"}]
        host (app/open! options)
        installation (store/active-installation (:store host))]
    (try
      (is (= identities (get-in installation [:config :host-plugins])))
      (is (= [:provided {:pinned true}] (runtime/run-entry (manager/capture! host) :test/read nil)))
      (is (= "prepared and wrapped" (:reply (app/run-task! host "initial" "native extensions"))))
      (let [profile {:instructions "child" :input-paths [] :output-paths []}
            prepared (subagents/prepare! {:profiles {"child" profile}}
                                         (:config host) "child" "test" {})]
        (is (not (contains? (:config prepared) :host-plugins))))
      (finally (app/close! host)))
    (testing "changing ordered native build declarations requires a different installation"
      (doseq [incompatible [(dissoc options :host-plugins)
                            (assoc options :host-plugins [])
                            (update options :host-plugins pop)
                            (update options :host-plugins #(vec (reverse %)))
                            (assoc-in options [:host-plugins 0 :build-id] "parent-v2")]]
        (is (= :installation/incompatible
               (:error/type (error-data #(app/open! incompatible)))))))
    (testing "supplying the same code identities reopens the committed installation"
      (let [reopened (app/open! (dissoc options :workspace))]
        (try
          (is (= installation (store/active-installation (:store reopened))))
          (is (= [:provided {:pinned true}]
                 (runtime/run-entry (manager/capture! reopened) :test/read nil)))
          (is (= "prepared and wrapped" (:reply (app/run-task! reopened "reopened" "still native"))))
          (finally (app/close! reopened)))))))

(deftest an-empty-trusted-plugin-list-preserves-the-default-host
  (let [options (model-options (temp-dir))
        host (app/open! options)]
    (try
      (is (not (contains? (:config (store/active-installation (:store host))) :host-plugins)))
      (is (= "original" (:reply (app/run-task! host "default" "standard host"))))
      (finally (app/close! host)))
    (let [reopened (app/open! (assoc options :host-plugins []))]
      (try
        (is (= "original" (:reply (app/run-task! reopened "legacy" "empty extensions"))))
        (finally (app/close! reopened))))
    (is (= :host/plugin-identity
           (:error/type (error-data #(app/open! (assoc options :host-plugins [{}]))))))))

(deftest native-task-contracts-are-available-to-package-management-and-inspection
  (let [tool-name "check_native_dependencies"
        contract (assoc dependencies/descriptor :tool-name tool-name :id "native-checker-v1")
        checker (assoc (fragment :test/checker)
                       :scope {}
                       :program {:components {:test/consumer {:handler :test/read-model-service
                                                               :requires {:source :test/model-service}}}
                                 :wiring {} :entries #{:test/consumer}}
                       :handlers {:test/read-model-service (fn [{:keys [dependencies]}] (:source dependencies))}
                       :contributions {:contract {:target :harness/task-contracts
                                                  :value {:key tool-name :value contract}}})
        options (-> (model-options (temp-dir))
                    (assoc :host-plugins [{:build-id "checker-v1" :fragment checker}])
                    (assoc-in [:model-plugin :program :components :test/model-provider]
                              {:handler :test/model-service :provides #{:test/model-service}})
                    (assoc-in [:model-plugin :handlers :test/model-service] (constantly :model-service)))
        manifest (assoc manifest :tool-name tool-name)
        host (app/open! options)]
    (try
      (let [bundle (manager/capture! host)
            inspection (manager/inspect host bundle "authoring" tool-name)
            result (app/invoke-tool! host "author" "plugin_manager"
                                     {:action "save_package" :manifest manifest
                                      :source "(ns plugin) (defn check [_] {:violations []})"})]
        (is (= :model-service (runtime/run-entry bundle :test/consumer nil)))
        (is (= ["native-checker-v1" "pure-checker"] ((juxt :id :kind) (:contract inspection))))
        (is (= "native-checker-v1" (:id (tasks/resolve! (get-in host [:worker :task-registry]) manifest))))
        (is (= :completed (:status result)))
        (is (= manifest (get-in result [:result :manifest])))
        (is (string? (get-in result [:result :package-id]))))
      (finally (app/close! host)))
    (let [reopened (app/open! (dissoc options :workspace))]
      (try
        (is (= "native-checker-v1" (:id (tasks/resolve! (:task-registry reopened) manifest))))
        (finally (app/close! reopened))))))
