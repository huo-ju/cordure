(ns ca.jhuo.harness.pure-tool-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.p3-demo :as demo]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]))

(defn open!
  ([directory] (open! directory {}))
  ([directory options]
  (app/open!
   (merge {:directory directory :workspace (demo/prepare-workspace! (.resolve (files/path directory) "workspace"))
    :allowed-paths demo/paths :provider {:kind "scripted"} :model-build-id "pure-tool-test-v1"
    :model-plugin
    {:plugin/id :test/pure-tool :program seed/empty-program :handlers {}
     :contributions {:model {:target :harness/models
                            :value {:key :scripted :value {:adapter :test/call :managed? true}}}}
     :adapters {:test/call
                (fn [{:keys [command]}]
                  (let [message (last (:messages command))]
                    (if (= :tool (:role message))
                      {:type :final :content (pr-str (:content message))}
                      (merge {:type :tool-call :call/id (:request/id command)}
                             (files/decode (:content message))))))}}} options))))

(defn invoke! [host session tool arguments]
  (let [result (app/run-task! host session (pr-str {:tool tool :arguments arguments}))]
    {:status (:status result) :value (files/decode (:reply result))}))

(defn -main [& [directory]]
  (let [host (open! directory)]
    (try
      (let [before (count (store/records (:store host) :packages))]
        (prn {:generic (invoke! host "new-jvm-generic" "sum_values" {:values [7 -2] :tag "新" :enabled false})
              :checker (invoke! host "new-jvm-checker" "check_edn_config"
                                {:paths ["config.edn"] :rules [{:path ["enabled"] :type "any"}]})
              :before before :after (count (store/records (:store host) :packages))
              :revision (:revision (store/active-installation (:store host)))}))
      (finally (app/close! host)))))
