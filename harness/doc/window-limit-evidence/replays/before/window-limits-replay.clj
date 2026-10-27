(require '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.effect-fixture :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.manager :as manager]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json])
(import '[java.nio.file Files CopyOption])
(let [[original destination mode] *command-line-args*
      root (.toAbsolutePath (files/mkdirs! destination))
      cases [["initial" "pkg-5806ce483c55ce33df7aba596669cb93c5f9ed52b3334bc2858673f6f9bfc679"]
             ["write-corrected" "pkg-e2d097c163053ead0938deaea546ccb45016cbef480e0629d3873e85fa0305f2"]]
      results
      (mapv
       (fn [[name package-id]]
         (let [source-root (.resolve (files/path original) package-id)
               directory (files/mkdirs! (.resolve root name))
               snapshot (files/mkdirs! (.resolve directory "input"))
               _ (doseq [name ["package.edn" "plugin.clj"]]
                   (Files/copy (.resolve source-root name) (.resolve snapshot name) (make-array CopyOption 0)))
               record (files/decode (files/read-bounded (.resolve snapshot "package.edn") 65536))
               windows (vec (for [[example-index example] (map-indexed vector (get-in record [:manifest :examples]))
                                  [effect-index effect] (map-indexed vector (get example "effects"))
                                  :when (= "read" (get effect "tool"))]
                              {:example-index example-index :effect-index effect-index
                               :limit (get-in effect ["arguments" "limit"])}))
               _ (assert (and (seq windows) (every? #(= 50000 (:limit %)) windows)))
               source (files/read-bounded (.resolve snapshot "plugin.clj") 262144)
               _ (assert (= (:source-sha256 record) (files/sha256 source)))
               host (fixture/open! directory)]
           (try
             (let [candidate (fixture/candidate! host "revalidate-original-model-source" (:manifest record) source)
                   check (:check candidate)
                   events (mapv (comp files/decode :data) (store/query (:store host) "SELECT data FROM events ORDER BY session_id,seq" []))
                   effects (count (filter #(= :effect/requested (:event/type %)) events))
                   revision (:revision (manager/capture! host))
                   limit-error? (boolean (some (fn [failure]
                                                 (and (= :schema/invalid (:error/type failure))
                                                      (some #(and (= :maximum (:code %))
                                                                  (= ["effects" 0 "arguments" "limit"] (:path %)))
                                                            (:problems failure)))) (:failures check)))
                   original? (every? #(= (files/sha256-file (.resolve source-root %))
                                         (files/sha256-file (.resolve snapshot %))) ["package.edn" "plugin.clj"])
                   expected (if (and (= mode "before") (= name "write-corrected")) :accept :reject)
                   result {:case name :mode mode :original-package-id package-id :new-package-id (:package-id candidate)
                           :source-sha256 (:source-sha256 record)
                           :original-record-sha256 (files/sha256-file (.resolve source-root "package.edn"))
                           :original-bytes-unchanged? original? :original-read-windows windows
                           :expected-decision expected :decision (:decision check) :passed (:passed check) :total (:total check)
                           :failures (:failures check) :actual-effects effects :installation-revision revision
                           :window-limit-rejected? limit-error?
                           :accepted? (and (= expected (:decision check)) original? (zero? effects) (zero? revision)
                                           (= (= mode "after") limit-error?))}]
               (files/write-new! (.resolve directory "evaluation.edn") (files/encode check))
               (files/write-new! (.resolve directory "events.edn") (files/encode events))
               (prn (select-keys result [:case :mode :decision :passed :total :accepted? :actual-effects :window-limit-rejected?])) (flush)
               result)
             (finally (app/close! host))))) cases)
      summary {:purpose "Revalidate two unchanged model candidates containing read limit=50000; compare the old and corrected host contracts without model calls or real effects."
               :mode mode :accepted? (every? :accepted? results) :results results}]
  (files/write-new! (.resolve root "summary.edn") (files/encode summary))
  (files/write-new! (.resolve root "summary.json") (json/write-str (schema/json-value summary)))
  (shutdown-agents)
  (System/exit (if (:accepted? summary) 0 2)))
