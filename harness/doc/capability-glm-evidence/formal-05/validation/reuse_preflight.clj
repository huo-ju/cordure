(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [[original-directory derived-directory validated-repository repository] *command-line-args*
      original (files/path original-directory)
      derived (files/path derived-directory)
      identity (cohort/read! original "identity.edn")
      result (cohort/read! original "preflight.edn")
      source (cohort/source-manifest repository)
      canonical (str (.toRealPath (files/path repository) (make-array java.nio.file.LinkOption 0)))
      _ (assert (not (cohort/exists? derived)))
      _ (assert (:passed? result))
      _ (assert (= source (:source identity) (:source result)
                   (cohort/source-manifest validated-repository)))
      _ (assert (= (:repository identity)
                   (str (.toRealPath (files/path validated-repository) (make-array java.nio.file.LinkOption 0)))))
      _ (assert (= (:mounts identity) (fixture/mounts)))
      _ (assert (= (:toolchain identity) (:toolchain result) (cohort/toolchain)))
      _ (cohort/verify-toolchain! (:toolchain identity))
      _ (assert (= (files/sha256-file (.resolve (files/path repository) "README.md"))
                   (files/sha256-file (.resolve (files/path validated-repository) "README.md"))))
      proof {:kind :source-identical-preflight-relocation
             :at (str (java.time.Instant/now))
             :original-directory (str original)
             :original-repository (:repository identity)
             :execution-repository canonical
             :source-files (count source) :source-sha256 (files/digest source)
             :original-identity-sha256 (files/sha256-file (.resolve original "identity.edn"))
             :preflight-sha256 (files/sha256-file (.resolve original "preflight.edn"))
             :candidate-readme-sha256 (files/sha256-file (.resolve (files/path repository) "README.md"))
             :dependency-mounts-identical? true :toolchain-identical? true
             :tests-rerun? false :result-bytes-preserved? true}]
  (cohort/save! derived "identity.edn" (assoc identity :repository canonical :reuse proof))
  (fixture/copy-files! original derived [{:path "preflight.edn"}])
  (cohort/save! derived "preflight-reuse.edn" proof)
  (fixture/write! derived "preflight-reuse.json" (str (json/write-str proof :escape-slash false) "\n"))
  (println (json/write-str proof :escape-slash false)))
(shutdown-agents)
