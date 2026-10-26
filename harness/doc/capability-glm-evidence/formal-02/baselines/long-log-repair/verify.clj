(require '[clojure.test :as t] '[clojure.java.io :as io] '[clojure.string :as str])
(let [roots ["test"]
      namespaces (->> roots (mapcat #(file-seq (io/file %)))
                      (filter #(and (.isFile %) (str/ends-with? (.getName %) "_test.clj")))
                      (map #(with-open [r (java.io.PushbackReader. (io/reader %))] (second (read r)))) distinct sort)]
  (when (empty? namespaces) (throw (ex-info "No tests discovered" {})))
  (doseq [n namespaces] (require n))
  (let [result (apply t/run-tests namespaces)]
    (dotimes [i 4000] (println (str "diagnostic-padding-" i " ........................................................"))) (shutdown-agents) (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1))))
