(require '[ca.jhuo.harness.agent :as agent]
         '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.store :as store]
         '[clojure.java.io :as io])

(defn read-data [root relative]
  (files/decode (slurp (io/file root relative))))

(let [[root archive] *command-line-args*
      protocol (read-data root "protocol.edn")
      _ (assert (= protocol (read-data archive "protocol.edn")))
      _ (assert (= (:host-build-id protocol) (app/host-build-id "openai-compatible-v1")))
      _ (assert (= (:runner-sha256 protocol) (files/sha256 (slurp (io/file archive "runner.clj")))))
      source-checks
      (mapv (fn [{:keys [path sha256 bytes]}]
              (let [archived (io/file archive "host-source" path)
                    current (io/file (:repository protocol) path)]
                (assert (= sha256 (files/sha256-file (.toPath archived))
                           (files/sha256-file (.toPath current))))
                (assert (= bytes (.length archived) (.length current)))
                path)) (:sources protocol))
      stages (filterv #(.isFile (io/file archive (str % "-observations.edn")))
                      ["build" "sessions" "reuse"])
      observations (vec (mapcat #(read-data archive (str % "-observations.edn")) stages))
      durable (filter :durable? observations)
      provenance (read-data archive "audit.edn")]
  (assert (:all-sources-match-model? provenance))
  (with-open [s (store/open! (get-in protocol [:host-config :directory]))]
    (let [sessions (mapv :session_id (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" []))
          records (read-data archive "records.edn")
          _ (assert (= (:packages records) (store/records s :packages)))
          _ (assert (= (:evaluations records) (store/records s :evaluations)))
          commands (mapv #(-> % (update :data files/decode) (update :result files/decode))
                         (store/query s "SELECT * FROM commands ORDER BY rowid" []))
          _ (assert (every? #(= "settled" (:status %)) commands))
          checks
          (mapv (fn [id]
                  (let [export (read-data archive (str "sessions/" id ".edn"))
                        facts (store/events s id)
                        state (agent/replay nil facts)
                        observed (filter #(= id (:session/id %)) durable)
                        expected (cond
                                   (= id "fork") (remove #(= :session/forked (:event/type %)) facts)
                                   (#{"build" "reuse" "conversation"} id) facts
                                   :else nil)]
                    (assert (= facts (:events export)))
                    (assert (= state (:state export)))
                    (assert (= (:continuations export) (store/continuations s id)))
                    (when expected
                      (assert (= (mapv :event/id expected) (mapv :event/id observed))))
                    {:session id :event-count (count facts) :phase (:phase state)
                     :durable-observation-count (count observed)
                     :events-equal-store? true :projection-equal-replay? true
                     :observations-exactly-once? (when expected true)})) sessions)
          report {:kind :session-effects-archive-audit
                  :host-build-id (:host-build-id protocol) :source-files (count source-checks)
                  :sources-match-frozen-baseline? true :commands (count commands)
                  :all-commands-settled? true :all-sources-match-model? true
                  :stages (into {} (map (fn [stage] [stage (select-keys (read-data archive (str stage ".edn"))
                                                                      [:status :accepted?])])) stages)
                  :delta-events (count (filter #(= :model/delta (:event/type %)) observations))
                  :sessions checks :usage (:usage provenance)}]
      (files/write-new! (.toPath (io/file archive "commands.edn")) (files/encode commands))
      (files/write-new! (.toPath (io/file archive "verification.edn")) (files/encode report))
      (prn report))))
