(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [[previous-directory current-directory output-directory] *command-line-args*
      old (cohort/read! previous-directory "protocol.edn")
      current (cohort/read! current-directory "protocol.edn")
      _ (assert (= (:mounts old) (:mounts current)))
      _ (assert (= (:toolchain old) (:toolchain current)))
      _ (doseq [{:keys [source sha256]} (:mounts current)]
          (assert (= sha256 (files/sha256-file (files/path source)))))
      result {:at (str (java.time.Instant/now))
              :dependency-mounts-identical? true :current-files-match-digests? true
              :toolchain-identical? true :mount-count (count (:mounts current))
              :previous-protocol-sha256 (files/sha256-file (.resolve (files/path previous-directory) "protocol.edn"))
              :current-protocol-sha256 (files/sha256-file (.resolve (files/path current-directory) "protocol.edn"))}]
  (cohort/save! output-directory "dependency-continuity.edn" result)
  (println (json/write-str result :escape-slash false)))
(shutdown-agents)
