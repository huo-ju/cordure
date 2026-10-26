(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(defn json-file [root name]
  (json/read-str (slurp (str (.resolve root name)))))

(let [[primary-directory old-archive-directory] *command-line-args*
      root (files/path primary-directory)
      old (files/path old-archive-directory)
      protocol (cohort/read! root "protocol.edn")
      _ (cohort/verify-protocol! protocol)
      old-expected (:files (cohort/read! old "artifacts.edn"))
      old-actual (filterv #(not= "artifacts.edn" (:path %)) (fixture/manifest old))
      _ (cohort/ensure! (= old-expected old-actual) :preservation/diagnostic-archive-changed)
      interruption (.resolve root "interruption-01")
      retained (get (json-file interruption "interruption.json") "completed-retained")
      _ (doseq [record retained
                [filename key] [["summary.edn" "summary-sha256"]
                                ["events.edn" "events-sha256"]
                                ["workspace-after.edn" "workspace-after-sha256"]]]
          (cohort/ensure!
           (= (get record key)
              (files/sha256-file (.resolve root (str (get record "id") "/"
                                                    (get record "repetition") "/" filename))))
           :preservation/completed-result-changed))
      raw-counts
      (mapv (fn [repetition]
              (let [directory (.resolve interruption (str "raw/long-log-repair/" repetition))
                    expected (get (json-file directory "preservation-manifest.json") "files")]
                (doseq [[path digest] expected]
                  (cohort/ensure! (= digest (files/sha256-file (.resolve directory path)))
                                  :preservation/interrupted-file-changed))
                {:repetition repetition :files (count expected) :all-hashes-unchanged? true}))
            [1 2 3])
      result {:at (str (java.time.Instant/now))
              :source-and-dependencies-unchanged? true
              :source-files (count (:host-source protocol))
              :diagnostic-archive-files (count old-expected)
              :diagnostic-archive-unchanged? true
              :retained-completed-runs (count retained)
              :retained-result-hashes-unchanged? true
              :interrupted-runs raw-counts
              :interrupted-files (reduce + (map :files raw-counts))}]
  (println (json/write-str result :escape-slash false))
  (shutdown-agents))
