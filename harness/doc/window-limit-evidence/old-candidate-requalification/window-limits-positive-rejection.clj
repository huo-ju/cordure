(require '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager])
(Class/forName "org.sqlite.JDBC")
(let [[original destination] *command-line-args*
      root (.toAbsolutePath (files/path destination))
      candidate (files/decode (files/read-bounded (.resolve root "candidate.edn") 1048576))
      check (:check candidate)
      input (.resolve root "input")
      record (files/decode (files/read-bounded (.resolve input "package.edn") 65536))]
  (with-open [db (DriverManager/getConnection (str "jdbc:sqlite:file:" (.resolve root "store/harness.sqlite") "?mode=ro"))]
    (let [s {:db db :mutex (Object.)}
          events (mapv (comp files/decode :data) (store/query s "SELECT data FROM events ORDER BY session_id,seq" []))
          effects (count (filter #(= :effect/requested (:event/type %)) events))
          revision (:revision (first (store/query s "SELECT MAX(revision) AS revision FROM installations" [])))
          unchanged? (every? #(= (files/sha256-file (.resolve (files/path original) %))
                                 (files/sha256-file (.resolve input %))) ["package.edn" "plugin.clj"])
          result {:purpose "Attempt to install the unchanged successful glm-01 package on the final host and then execute independent cases."
                  :outcome "rejected-before-installation" :acceptance-passed? false
                  :source-sha256 (:source-sha256 record) :original-bytes-unchanged? unchanged?
                  :check check :actual-effects effects :installation-revision revision
                  :independent-cases-run 0 :fresh-jvm-reuse-run? false
                  :reason "The first author trace still uses exec.status=completed. The earlier exec status contract repair correctly rejects it, even though the implementation succeeded on the original host. No source or manifest was repaired by hand."}]
      (assert (and unchanged? (= :reject (:decision check)) (zero? effects) (zero? revision)))
      (assert (some #(= [{:code :enum :path ["effects" 3 "result" "status"]}] (:problems %)) (:failures check)))
      (files/write-new! (.resolve root "events.edn") (files/encode events))
      (files/write-new! (.resolve root "rejection.edn") (files/encode result))
      (files/write-new! (.resolve root "rejection.json") (json/write-str (schema/json-value result)))
      (prn (select-keys result [:outcome :acceptance-passed? :actual-effects :installation-revision :original-bytes-unchanged?])))))
