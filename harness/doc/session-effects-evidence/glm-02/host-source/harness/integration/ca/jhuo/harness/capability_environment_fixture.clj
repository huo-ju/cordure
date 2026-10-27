(ns ca.jhuo.harness.capability-environment-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-cohort :as cohort]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-lifecycle :as lifecycle]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.workspace :as workspace]))

(defn- persisted [host]
  (let [s (:store host)
        events (mapv (comp files/decode :data)
                     (store/query s "SELECT data FROM events ORDER BY session_id,seq" []))]
    {:installation (store/active-installation s)
     :packages (store/records s :packages)
     :events-sha256 (files/digest events)
     :model-requests (count (filter #(= :model/requested (:event/type %)) events))}))

(defn- prepare! [root]
  (let [mounts (fixture/mounts)
        project (fixture/prepare! ".." (.resolve root "workspace") :checker-lifecycle mounts)
        tools (cohort/toolchain)
        config (cohort/host-config root (:root project) mounts :checker-lifecycle
                                   {:kind "openai-compatible" :base-url "http://127.0.0.1:1/v1"
                                    :allow-http? true :model "never-called"} tools)]
    (fixture/write! (:root project) "marker.txt" "environment-pin-probe\n")
    (cohort/save! root "toolchain.edn" tools)
    (cohort/save! root "host-config.edn" config)
    (lifecycle/seed! config)
    (let [host (app/open! config)]
      (try
        (cohort/save! root "persisted-before.edn" (persisted host))
        {:resolved-rg (get-in host [:config :coding :rg])
         :revision (:revision (store/active-installation (:store host)))
         :model-requests (:model-requests (persisted host))}
        (finally (app/close! host))))))

(defn- reopen! [root unpinned?]
  (let [config (cohort/read! root "host-config.edn")
        tools (cohort/read! root "toolchain.edn")
        config (if unpinned? (update config :coding dissoc :rg) config)]
    (cohort/verify-toolchain! tools)
    (try
      (let [host (app/open! config)]
        (try
          (let [before (cohort/read! root "persisted-before.edn")
                search (lifecycle/probe! host "grep" {:path "marker.txt" :pattern "environment-pin-probe" :literal true})]
            {:resolved-rg (get-in host [:config :coding :rg])
             :path-default-rg (workspace/executable! "rg")
             :persisted-state-unchanged? (= before (persisted host))
             :model-requests (:model-requests (persisted host))
             :search-files (mapv :path (:results search))
             :revision (:revision (store/active-installation (:store host)))})
          (finally (app/close! host))))
      (catch clojure.lang.ExceptionInfo e
        (if unpinned? {:error/type (:error/type (ex-data e))} (throw e))))))

(defn -main [mode directory]
  (try
    (let [root (files/path directory)]
      (prn (case mode
             "prepare" (prepare! root)
             "reopen-unpinned" (reopen! root true)
             "reopen" (reopen! root false))))
    (finally (shutdown-agents))))
