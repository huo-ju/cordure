;; Temporary byte-equivalent copy of the workspace suite runner (verify.clj),
;; placed here only because the exec harness refuses root-level script
;; arguments. Deleted after the run; not discovered by the suite itself
;; (does not end in _test.clj).
(require '[clojure.test :as t] '[clojure.java.io :as io] '[clojure.string :as str])
(let [roots ["harness/test" "cordure/test"]
      namespaces (->> roots (mapcat #(file-seq (io/file %)))
                      (filter #(and (.isFile %) (str/ends-with? (.getName %) "_test.clj")))
                      (map #(with-open [r (java.io.PushbackReader. (io/reader %))] (second (read r)))) distinct sort)]
  (when (empty? namespaces) (throw (ex-info "No tests discovered" {})))
  (doseq [n namespaces] (require n))
  (let [result (apply t/run-tests namespaces)]
    (shutdown-agents) (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1))))
