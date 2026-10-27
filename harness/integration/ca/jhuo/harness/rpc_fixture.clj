(ns ca.jhuo.harness.rpc-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.rpc :as rpc]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store])
  (:import [java.nio.file Files LinkOption OpenOption StandardOpenOption]))

(defn open! [directory]
  (let [root (files/path directory)]
    (app/open!
     {:directory (str (.resolve root "store")) :workspace (str root)
      :model-build-id "rpc-process-fixture-v1"
      :model-plugin
      {:plugin/id :test/rpc :program seed/empty-program :handlers {}
       :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/rpc}}}}
       :adapters
       {:test/rpc
        (fn [{:keys [command context]}]
          (let [text (:content (last (:messages command)))]
            (Files/write (.resolve root "model-calls.edn") (files/utf8 (str (files/encode (select-keys command [:request/id :messages])) "\n"))
                         (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/APPEND]))
            (when-let [observe (:on-event context)]
              (observe {:event/type :model/delta :request/id (:request/id command) :delta {:content "fixture-delta"}}))
            (when (= "wait" text)
              (loop []
                (driver/check-context! context)
                (when-not (Files/exists (.resolve root "release") (make-array LinkOption 0))
                  (Thread/sleep 5) (recur))))
            {:type :final :content (str "echo: " text)}))}}})))

(defn -main [& [directory mode workers]]
  (binding [*out* *err*]
    (if (= "records" mode)
      (with-open [s (store/open-records! (.resolve (files/path directory) "store"))]
        (rpc/serve! {:store s}))
      (let [host (if (= "platform" mode)
                   ((requiring-resolve 'ca.jhuo.harness.platform-fixture/open!) directory)
                   (open! directory))]
        (try
          (rpc/serve! {:host host :operation-options {:workers (if workers (parse-long workers) 2)
                                                     :max-active-sessions 4}})
          (finally (app/close! host)))))))
