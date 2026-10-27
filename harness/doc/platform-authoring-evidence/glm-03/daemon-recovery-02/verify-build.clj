(require '[ca.jhuo.harness.agent :as agent]
         '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json]
         '[clojure.java.io :as io])
(import '[java.sql DriverManager])
(Class/forName "org.sqlite.JDBC")
(let [[root output] *command-line-args*
      read-data #(files/decode (slurp (io/file root %)))
      protocol (read-data "protocol.edn")
      summary (read-data "build.edn")
      observations (read-data "build-observations.edn")
      durable (filter #(and (:durable? %) (= "build" (:session/id %))) observations)
      database (io/file (get-in protocol [:host-config :directory]) "harness.sqlite")]
  (assert (= (:host-build-id protocol) (app/host-build-id "openai-compatible-v1")))
  (with-open [db (DriverManager/getConnection (str "jdbc:sqlite:file:" (.getAbsolutePath database) "?mode=ro"))]
    (let [s {:db db :mutex (Object.)}
          facts (store/events s "build")
          state (agent/replay nil facts)
          unsettled (:n (first (store/query s "SELECT COUNT(*) AS n FROM commands WHERE status!='settled'" [])))
          result {:kind :surviving-build-completion-verification
                  :build (select-keys summary [:stage :status :accepted? :packages-before :packages-after])
                  :event-count (count facts) :durable-observation-count (count durable)
                  :delta-count (count (filter #(= :model/delta (:event/type %)) observations))
                  :phase (:phase state) :unsettled-commands unsettled
                  :last-turn-status (:status (last (filter #(= :turn/end (:event/type %)) facts)))
                  :durable-observations-match? (= (mapv :event/id facts) (mapv :event/id durable))
                  :original-process-exit-code nil
                  :stdout-capture-interrupted? true}]
      (assert (= :idle (:phase state)))
      (assert (zero? unsettled))
      (assert (:durable-observations-match? result))
      (assert (= (:status summary) (:last-turn-status result)))
      (files/write-new! (files/path output) (json/write-str (schema/json-value result)))
      (prn result))))
