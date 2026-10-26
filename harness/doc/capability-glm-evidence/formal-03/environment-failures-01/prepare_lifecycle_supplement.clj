(require '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.capability-lifecycle :as lifecycle]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json])
(import '[java.time Instant])

(let [[original-directory supplement-directory export-directory] *command-line-args*
      original (files/path original-directory) supplement (files/path supplement-directory)
      archive (files/path export-directory) protocol (cohort/read! original "protocol.edn")
      _ (cohort/verify-protocol! protocol)
      _ (cohort/ensure! (not (cohort/exists? supplement)) :supplement/already-exists)
      mounts (mapv #(select-keys % [:source :target]) (:mounts protocol))
      observations
      (mapv
       (fn [repetition]
         (let [old (.resolve original (str "checker-lifecycle/" repetition))
               destination (.resolve archive (str repetition))
               root (.resolve supplement (str "checker-lifecycle/" repetition))
               summary (cohort/read! old "summary.edn")
               sentinel (cohort/read! old "sentinel.edn")
               old-config (cohort/read! old "host-config.edn")
               before-open (with-open [s (store/open! (:directory old-config))]
                             (store/query s "SELECT session_id,data FROM events ORDER BY rowid" []))
               _ (cohort/ensure! (and (= :harness-error (:outcome summary))
                                     (= 0 (get-in summary [:usage :requests]))) :supplement/not-pre-model-failure)
               host (app/open! old-config)
               reopened
               (try
                 (cohort/ensure! (= (:installation sentinel) (store/active-installation (:store host))) :supplement/installation-changed)
                 (cohort/ensure! (= before-open (store/query (:store host) "SELECT session_id,data FROM events ORDER BY rowid" [])) :supplement/reopen-effects)
                 {:old-installation-opened? true :events-unchanged? true
                  :host-build-id (:host-build-id host) :worker-id (get-in host [:worker :id])
                  :resolved-rg (get-in host [:config :coding :rg])}
                 (finally (app/close! host)))
               project (fixture/prepare! (:repository protocol) (.resolve root "workspace") :checker-lifecycle mounts)
               _ (cohort/ensure! (= (:before (cohort/read! old "workspace-before.edn")) (:before project)) :supplement/baseline-changed)
               config (cohort/host-config root (:root project) mounts :checker-lifecycle (:provider protocol))
               _ (cohort/save! root "workspace-before.edn" project)
               _ (cohort/save! root "host-config.edn" config)
               new-sentinel (lifecycle/seed! config)
               package-content (fn [directory package-id]
                                 (with-open [s (store/open! directory)]
                                   (select-keys (store/record s :packages package-id)
                                                [:manifest :source-sha256 :worker-runtime-id])))
               _ (cohort/ensure! (= (package-content (:directory old-config) (:sentinel-package sentinel))
                                     (package-content (:directory config) (:sentinel-package new-sentinel)))
                                 :supplement/sentinel-content-changed)
               _ (cohort/save! root "sentinel.edn" new-sentinel)
               _ (with-open [s (store/open! (:directory config))]
                   (cohort/ensure! (and (empty? (store/events s "task"))
                                         (= 1 (count (store/records s :packages)))) :supplement/invalid-seed))
               observation {:case/id :checker-lifecycle :repetition repetition
                            :original-outcome :harness-error :original-model-requests 0
                            :cause :launcher-path-resolved-different-rg :reopen reopened
                            :baseline-identical? true :sentinel-package-content-identical? true
                            :original-directory (str old) :supplement-directory (str root)}]
           (fixture/copy-files! old destination
                                (mapv #(hash-map :path %)
                                      ["summary.edn" "events.edn" "run-start.edn" "workspace-before.edn"
                                       "workspace-after.edn" "host-config.edn" "sentinel.edn" "launcher-result.json"
                                       "phase-1-process.edn" "phase-2-process.edn" "phase-1-acceptance.edn" "phase-2-acceptance.edn"]))
           (cohort/save! destination "environment-recovery.edn" observation)
           (cohort/emit! {:phase :supplement-ready :repetition repetition :model-calls 0 :baseline-identical? true})
           observation)) [1 2 3])
      record {:at (str (Instant/now)) :kind :environment-correction-supplement
              :original-directory original-directory :supplement-directory supplement-directory
              :runs 3 :source-model-limits-and-contracts-unchanged? true
              :original-rg "/home/huoju/.codex/packages/app-server-daemon/releases/0.164.0-x86_64-unknown-linux-musl/codex-path/rg"
              :service-default-rg "/usr/bin/rg" :observations observations}]
  (fixture/copy-files! original supplement [{:path "protocol.edn"} {:path "preflight.edn"}])
  (doseq [destination [supplement archive]]
    (cohort/save! destination "supplement.edn" record)
    (fixture/write! destination "supplement.json" (str (json/write-str record :escape-slash false) "\n")))
  (fixture/write! archive "prepare_lifecycle_supplement.clj" (slurp "target/capability-glm/prepare_lifecycle_supplement.clj"))
  (prn (select-keys record [:at :kind :runs :source-model-limits-and-contracts-unchanged?]))
  (shutdown-agents))
