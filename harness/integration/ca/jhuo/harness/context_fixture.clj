(ns ca.jhuo.harness.context-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]))

(defn open! [directory]
  (app/open!
   {:directory directory :workspace (str (files/mkdirs! (.resolve (files/path directory) "workspace")))
    :context {:trigger-bytes 2048 :recent-bytes 512 :summary-bytes 512}
    :provider {:kind "scripted"} :model-build-id "context-recovery-test-v1"
    :model-plugin
    {:plugin/id :test/context :program seed/empty-program :handlers {}
     :contributions {:model {:target :harness/models
                            :value {:key :test :value {:adapter :test/context}}}}
     :adapters {:test/context (fn [{:keys [command]}]
                               {:type :final :content (if (= :context/summary (:purpose command))
                                                        "Earlier user constraints and completed work retained."
                                                        "Finished current task.")})}}}))

(defn -main [& [directory]]
  (let [host (open! directory)]
    (try
      (let [before (:context/summary (app/session-state host "session"))
            result (app/resume! host "session")]
        (prn {:status (:status result) :before before :after (get-in result [:state :context/summary])
              :events (store/events (:store host) "session")}))
      (finally (app/close! host)))))
