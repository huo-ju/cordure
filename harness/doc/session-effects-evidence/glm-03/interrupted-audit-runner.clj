(require '[ca.jhuo.harness.agent :as agent]
         '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.contracts :as contracts]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.p2-audit :as audit]
         '[ca.jhuo.harness.packages :as packages]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[clojure.java.io :as io]
         '[clojure.pprint :as pprint])

(let [[root archive] *command-line-args*
      read-data (fn [base relative] (files/decode (slurp (io/file base relative))))
      write-new (fn [relative value]
                  (files/write-new! (.toPath (io/file archive relative)) (with-out-str (pprint/pprint value))))
      protocol (read-data root "protocol.edn")
      _ (assert (= protocol (read-data archive "protocol.edn")))
      _ (assert (= (:host-build-id protocol) (app/host-build-id "openai-compatible-v1")))
      _ (assert (= (:runner-sha256 protocol) (files/sha256 (slurp (io/file archive "runner.clj")))))
      _ (doseq [{:keys [path sha256 bytes]} (:sources protocol)]
          (let [archived (io/file archive "host-source" path) current (io/file (:repository protocol) path)]
            (assert (= sha256 (files/sha256-file (.toPath archived)) (files/sha256-file (.toPath current))))
            (assert (= bytes (.length archived) (.length current)))))
      input-files-intact?
      (every? (fn [{:keys [path sha256]}]
                (= sha256 (files/sha256-file (.toPath (io/file (get-in protocol [:host-config :workspace]) path)))
                   (files/sha256-file (.toPath (io/file archive "workspace" path))))) (:workspace-before protocol))]
  (assert input-files-intact?)
  (with-open [s (store/open! (get-in protocol [:host-config :directory]))]
    (let [sessions (mapv :session_id (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" []))
          events (into {} (map (fn [id] [id (store/events s id)])) sessions)
          all-events (vec (mapcat val events))
          records (read-data archive "records.edn")
          _ (assert (= (:packages records) (store/records s :packages)))
          _ (assert (= (:evaluations records) (store/records s :evaluations)))
          provenance
          (mapv (fn [package]
                  (let [verified (packages/verify! s (:package-id package) (:worker-runtime-id package))
                        request (first (filter #(= (:created-command package) (get-in % [:command :command/id])) all-events))
                        command (:command request)
                        proposed (filter #(= (:call/id command) (:call/id %))
                                         (mapcat #(get-in % [:response :calls]) all-events))
                        source? (= (:source verified) (get-in command [:arguments :source]))
                        manifest-json? (= (schema/json-value (:manifest verified))
                                          (schema/json-value (get-in command [:arguments :manifest])))
                        exact? (and (= "plugin_manager" (:tool command))
                                    (= "save_package" (get-in command [:arguments :action]))
                                    (= 1 (count proposed))
                                    (= (select-keys command [:tool :call/id :arguments]) (first proposed))
                                    source? manifest-json?)]
                    (assert exact?)
                    {:package-id (:package-id package) :source-sha256 (:source-sha256 package)
                     :command/id (:created-command package) :call/id (:call/id command)
                     :source-equal? source? :manifest-equal-as-json? manifest-json?
                     :manifest-equal-as-edn? (= (:manifest verified) (get-in command [:arguments :manifest]))
                     :exact-model-submission? exact?})) (:packages records))
          usage ((ns-resolve 'ca.jhuo.harness.p2-audit 'usage) all-events)
          audit-result {:format 1 :kind :real-model-provenance-and-usage
                        :original-audit-error :acceptance/provenance
                        :normalization-note "Stored nested manifest keys are strings; decoded model keys are keywords. Compare manifests as JSON values and source strings exactly."
                        :all-sources-match-model? true :packages provenance :usage usage}
          commands (mapv #(-> % (update :data files/decode) (update :result files/decode))
                         (store/query s "SELECT * FROM commands ORDER BY rowid" []))
          checks (mapv (fn [id]
                         (let [export (read-data archive (str "sessions/" id ".edn"))
                               facts (get events id) state (agent/replay nil facts)]
                           (assert (= facts (:events export)))
                           (assert (= state (:state export)))
                           (assert (= (:continuations export) (store/continuations s id)))
                           {:session id :event-count (count facts) :phase (:phase state)
                            :events-equal-store? true :projection-equal-replay? true})) sessions)
          report {:kind :interrupted-session-effects-archive-audit :accepted? false
                  :host-build-id (:host-build-id protocol) :source-files (count (:sources protocol))
                  :sources-match-frozen-baseline? true :packages (count (:packages records))
                  :evaluations (count (:evaluations records)) :commands (count commands)
                  :all-commands-settled? (every? #(= "settled" (:status %)) commands)
                  :unfinished-commands (mapv #(select-keys % [:id :status :attempt])
                                             (remove #(= "settled" (:status %)) commands))
                  :active-revision (:revision (store/active-installation s))
                  :all-sources-match-model? true :input-files-intact? input-files-intact?
                  :transient-observations-available? false :raw-call-audit-available? false
                  :effect-requests (count (filter #(= :effect/requested (:event/type %)) all-events))
                  :sessions checks :usage usage}]
      (write-new "audit.edn" audit-result)
      (write-new "commands.edn" commands)
      (write-new "verification.edn" report)
      (pprint/pprint report))))
