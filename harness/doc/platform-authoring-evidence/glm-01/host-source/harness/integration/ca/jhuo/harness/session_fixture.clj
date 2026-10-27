(ns ca.jhuo.harness.session-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]))

(defn open! [directory]
  (app/open!
   {:directory (str (.resolve (files/path directory) "store")) :workspace (str directory)
    :model-build-id "session-restart-fixture-v1"
    :model-plugin
    {:plugin/id :test/session :program seed/empty-program :handlers {}
     :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/session}}}}
     :adapters {:test/session (fn [{:keys [command]}]
                               {:type :final :content (str "done: " (:content (last (:messages command))))})}}}))

(defn -main [& [directory]]
  (let [host (open! directory)]
    (try
      (let [first (app/resume! host "s") second (app/resume! host "s")]
        (prn {:first (select-keys first [:status :reply]) :second (select-keys second [:status :reply])
              :state (:state second) :events (store/events (:store host) "s")}))
      (finally (app/close! host)))))
