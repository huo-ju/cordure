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

(defn run-mutation-matrix!
  "Resolves the test set from a mutation matrix and verifies that every case's
   expected result is declared by the referenced test Var before running it."
  [matrix]
  (let [cases (:cases matrix)
        ids (mapv :id cases)
        _ (when-not (= (count ids) (count (set ids)))
            (throw (ex-info "Mutation matrix contains duplicate case ids"
                            {:error/type :gate-evidence/duplicate-case})))
        _ (doseq [ns-name (set (map (comp symbol namespace :test/var) cases))]
            (require ns-name))
        resolved (mapv (fn [case]
                         (let [test-symbol (:test/var case)
                               test-var (or (resolve test-symbol)
                                            (throw (ex-info "Mutation test Var does not exist"
                                                            {:error/type :gate-evidence/var-missing
                                                             :var test-symbol})))]
                           (when-not (= (:expected case)
                                        (get-in (meta test-var)
                                                [:mutation/cases (:id case)]))
                             (throw (ex-info "Mutation case is not bound to its expected assertion"
                                             {:error/type :gate-evidence/case-mismatch
                                              :case/id (:id case)
                                              :expected (:expected case)
                                              :var test-symbol})))
                           test-var))
                       cases)
        report (run-vars! (distinct resolved))
        expected (:gate matrix)]
    (when (and expected
               (not= expected (select-keys report (keys expected))))
      (throw (ex-info "Mutation Gate result differs from its matrix"
                      {:error/type :gate-evidence/result-mismatch
                       :expected expected :actual report})))
    report))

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
