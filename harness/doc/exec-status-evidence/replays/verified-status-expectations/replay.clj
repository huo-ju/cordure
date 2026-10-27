(require '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.effect-fixture :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.manager :as manager]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json])
(import '[java.nio.file Files CopyOption])
(let [[original destination] *command-line-args*
      root (.toAbsolutePath (files/mkdirs! destination))
      cases [["glm-01" "pkg-7e71593d713de15acfe918855f102d3585fd6af29d91a3f103e07f8022ff9400" :reject]
             ["glm-03" "pkg-80b90bfa113a42038720d6ecf372bf3e821b0174fa13b5447aaac4740cbb223d" :reject]
             ["glm-02" "pkg-6fd354e303413d93a35667d5d39770d6a7980820022d802ad628198f55352440" :reject]]
      results
      (mapv
       (fn [[run package-id expected]]
         (let [source-root (.resolve (files/path original) (str "target/platform-authoring/" run "/store/packages/" package-id))
               directory (files/mkdirs! (.resolve root run))
               snapshot (files/mkdirs! (.resolve directory "input"))
               _ (doseq [name ["package.edn" "plugin.clj"]]
                   (Files/copy (.resolve source-root name) (.resolve snapshot name) (make-array CopyOption 0)))
               record (files/decode (files/read-bounded (.resolve snapshot "package.edn") 65536))
               statuses (vec (for [[example-index example] (map-indexed vector (get-in record [:manifest :examples]))
                                   [effect-index effect] (map-indexed vector (get example "effects"))
                                   :when (= "exec" (get effect "tool"))]
                               {:example-index example-index :effect-index effect-index
                                :status (get-in effect ["result" "status"])}))
               _ (assert (seq statuses))
               _ (assert (every? #(= (if (= run "glm-02") "ok" "completed") (:status %)) statuses))
               source (files/read-bounded (.resolve snapshot "plugin.clj") 262144)
               _ (assert (= (:source-sha256 record) (files/sha256 source)))
               host (fixture/open! directory)]
           (try
             (let [candidate (fixture/candidate! host "revalidate-original-model-source" (:manifest record) source)
                   check (:check candidate)
                   events (mapv (comp files/decode :data) (store/query (:store host) "SELECT data FROM events ORDER BY session_id,seq" []))
                   effects (count (filter #(= :effect/requested (:event/type %)) events))
                   revision (:revision (manager/capture! host))
                   status-error? (boolean (some (fn [failure]
                                                  (and (= :schema/invalid (:error/type failure))
                                                       (some #(and (= :enum (:code %))
                                                                   (= ["result" "status"] (take-last 2 (:path %))))
                                                             (:problems failure)))) (:failures check)))
                   result {:run run :original-package-id package-id :new-package-id (:package-id candidate)
                           :source-sha256 (:source-sha256 record)
                           :original-record-sha256 (files/sha256-file (.resolve source-root "package.edn"))
                           :original-bytes-unchanged? (every? #(= (files/sha256-file (.resolve source-root %))
                                                                 (files/sha256-file (.resolve snapshot %))) ["package.edn" "plugin.clj"])
                           :original-exec-statuses statuses
                           :expected-decision expected :decision (:decision check) :passed (:passed check) :total (:total check)
                           :failures (:failures check) :actual-effects effects :installation-revision revision
                           :accepted? (and (= expected (:decision check)) (zero? effects) (zero? revision)
                                           (or (= :accept expected) status-error?))}]
               (files/write-new! (.resolve directory "evaluation.edn") (files/encode check))
               (files/write-new! (.resolve directory "events.edn") (files/encode events))
               (prn (select-keys result [:run :decision :passed :total :accepted? :actual-effects])) (flush)
               result)
             (finally (app/close! host))))) cases)
      summary {:purpose "Revalidate unchanged real-model candidates against the corrected exec status contract. All three manifests have impossible exec status examples (completed or ok), including the source that passed actual execution. No model calls or real effects."
               :accepted? (every? :accepted? results) :results results}]
  (files/write-new! (.resolve root "summary.edn") (files/encode summary))
  (files/write-new! (.resolve root "summary.json") (json/write-str (schema/json-value summary)))
  (shutdown-agents)
  (System/exit (if (:accepted? summary) 0 2)))
