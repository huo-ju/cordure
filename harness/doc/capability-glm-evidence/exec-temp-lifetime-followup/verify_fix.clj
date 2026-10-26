(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [[cohort-directory fix-directory mode] *command-line-args*
      _ (assert (#{"copy" "applied"} mode))
      root (files/path cohort-directory)
      stage (files/path fix-directory)
      protocol (cohort/read! root "protocol.edn")
      before (:host-source protocol)
      after (cohort/source-manifest (.resolve stage "worktree"))
      by-path (fn [entries] (into {} (map (juxt :path identity)) entries))
      old-files (by-path before)
      new-files (by-path after)
      _ (assert (= (set (keys old-files)) (set (keys new-files))))
      changed (filterv #(not= (get old-files %) (get new-files %)) (sort (keys old-files)))
      _ (assert (= ["harness/src/ca/jhuo/harness/coding.clj"] changed))
      main (cohort/source-manifest (:repository protocol))
      _ (if (= "copy" mode)
          (cohort/verify-protocol! protocol)
          (assert (= after main)))
      provenance (json/read-str (slurp (str (.resolve stage "provenance.json"))))
      changed-path (first changed)
      _ (assert (= (get provenance "before_sha256") (:sha256 (get old-files changed-path))))
      _ (assert (= (get provenance "after_sha256") (:sha256 (get new-files changed-path))))
      result {:at (str (java.time.Instant/now))
              :mode mode :source-cohort "formal-03"
              :cohort-source-sha256 (files/digest before)
              :followup-source-sha256 (files/digest after)
              :source-file-count (count after)
              :changed-source-files changed
              :main-source-matches? (= (if (= "copy" mode) before after) main)
              :main-source-expected (if (= "copy" mode) :frozen-cohort :tested-followup)
              :changed-file-before (get old-files changed-path)
              :changed-file-after (get new-files changed-path)}]
  (println (json/write-str result :escape-slash false))
  (shutdown-agents))
