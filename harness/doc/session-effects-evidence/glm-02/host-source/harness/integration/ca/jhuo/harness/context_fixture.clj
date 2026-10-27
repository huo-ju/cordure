(ns ca.jhuo.harness.context-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]))

(defn open!
  ([directory] (open! directory {}))
  ([directory context-options]
  (app/open!
   {:directory directory :workspace (str (files/mkdirs! (.resolve (files/path directory) "workspace")))
    :context (merge {:trigger-bytes 2048 :recent-bytes 512 :summary-bytes 512} context-options)
    :provider {:kind "scripted"} :model-build-id "context-recovery-test-v1"
    :model-plugin
    {:plugin/id :test/context :program seed/empty-program :handlers {}
     :contributions {:model {:target :harness/models
                            :value {:key :test :value {:adapter :test/context}}}}
     :adapters {:test/context (fn [{:keys [command]}]
                               {:type :final :content (if (= :context/summary (:purpose command))
                                                        "Earlier user constraints and completed work retained."
                                                        "Finished current task.")})}}})))

(defn -main [& [directory fragment-size]]
  (let [host (open! directory (if fragment-size {:summary-input-bytes (parse-long fragment-size)} {}))]
    (try
      (let [before-state (app/session-state host "session")
            before (:context/summary before-state)
            result (app/resume! host "session")]
        (prn {:status (:status result) :before before :after (get-in result [:state :context/summary])
              :work-before (:context/work before-state) :work-after (get-in result [:state :context/work])
              :events (store/events (:store host) "session")}))
      (finally (app/close! host)))))
