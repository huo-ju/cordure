(require '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.p2-audit :as audit]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json]
         '[clojure.java.io :as io])
(import '[java.nio.file Files FileVisitOption LinkOption])
(let [[root archive] *command-line-args* all-events (atom []) stores (atom [])]
  (doseq [name ["verification" "parent-result"]
          :let [file (io/file root (str name ".edn"))]
          :when (.isFile file)]
    (files/write-new! (.toPath (io/file archive (str name ".json")))
                      (json/write-str (schema/json-value (files/decode (slurp file))))))
  (with-open [paths (Files/walk (files/path root) (make-array FileVisitOption 0))]
   (doseq [file (.toList paths)
           :when (and (Files/isRegularFile file (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
                      (= "harness.sqlite" (str (.getFileName file))))]
    (with-open [s (store/open-records! (.getParent file))]
      (let [relative (str (.relativize (files/path root) (.getParent file)))
            destination (.toPath (io/file archive "session-exports" (files/sha256 relative)))
            rows (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" [])]
        (swap! stores conj {:store relative :sessions (count rows)
                           :unsettled-commands (:n (first (store/query s "SELECT COUNT(*) AS n FROM commands WHERE status != 'settled'" [])))})
        (files/mkdirs! destination)
        (files/write-new! (.resolve destination "index.edn")
                          (files/encode {:store relative :sessions (mapv :session_id rows)}))
        (doseq [{:keys [session_id]} rows]
          (let [events (store/events s session_id)]
            (swap! all-events into events)
            (files/write-new! (.resolve destination (str (files/sha256 session_id) ".edn"))
                              (files/encode {:session/id session_id :events events}))))))))
  (let [requests (filter #(= :model/requested (:event/type %)) @all-events)
        bodies (map #(get-in % [:command :provider/request :body]) requests)
        turns (filter #(= :turn/start (:event/type %)) @all-events)
        budgets #{:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms}]
    (files/write-new! (.toPath (io/file archive "usage-and-records.json"))
                      (json/write-str
                       (schema/json-value
                        {:stores @stores :usage (#'audit/usage @all-events)
                         :no-max-tokens? (and (seq requests) (every? map? bodies)
                                             (not-any? #(contains? % :max_tokens) bodies))
                         :unbounded-model-budgets? (and (seq turns)
                                                       (every? #(= (zipmap budgets (repeat nil))
                                                                   (select-keys (:limits %) budgets)) turns))})))))
(println :exported)
