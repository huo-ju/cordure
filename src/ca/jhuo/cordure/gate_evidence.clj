(ns ca.jhuo.cordure.gate-evidence
  "Runner-owned, content-addressed test evidence. Documentation consumes this
   report instead of copying assertion counts by hand."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [clojure.test :as test]))

(defn run-vars!
  [vars]
  (let [ordered (vec (sort-by #(str (-> % meta :ns ns-name) "/"
                                     (-> % meta :name)) vars))
        counters
        (binding [test/*report-counters* (ref test/*initial-report-counters*)]
          (test/test-vars ordered)
          @test/*report-counters*)
        semantic
        {:evidence/type :clojure-test-run
         :test/vars (mapv #(symbol (str (-> % meta :ns ns-name))
                                  (str (-> % meta :name)))
                          ordered)
         :tests (:test counters 0)
         :assertions (+ (:pass counters 0) (:fail counters 0)
                        (:error counters 0))
         :failures (:fail counters 0)
         :errors (:error counters 0)}]
    (canonical/with-content-id :gate-evidence :evidence/id semantic)))

(defn -main [& names]
  (let [symbols (mapv symbol names)
        _ (doseq [ns-name (set (map (comp symbol namespace) symbols))]
            (require ns-name))
        vars (mapv #(or (resolve %)
                        (throw (ex-info "Gate test Var does not exist"
                                        {:error/type :gate-evidence/var-missing
                                         :var %})))
                   symbols)
        report (run-vars! vars)]
    (prn report)
    (when (or (pos? (:failures report)) (pos? (:errors report)))
      (System/exit 1))))
