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

(def ^:dynamic *mutation-case-results* nil)

(defn mutation-case!
  "Asserts and, under the matrix runner, records one mutation case result."
  [case-id expected actual]
  (when *mutation-case-results*
    (let [test-var (first test/*testing-vars*)]
      (swap! *mutation-case-results* conj
             {:id case-id
              :test/var (symbol (str (-> test-var meta :ns ns-name))
                                (str (-> test-var meta :name)))
              :expected expected :actual actual})))
  (test/is (= expected actual)))

(defn- validate-mutation-run! [matrix report results]
  (let [gate (:gate matrix)
        cases (:cases matrix)
        expected-by-id (into {} (map (juxt :id identity)) cases)
        result-ids (mapv :id results)]
    (when-not (map? gate)
      (throw (ex-info "Mutation matrix must declare a Gate result"
                      {:error/type :gate-evidence/gate-missing})))
    (when-not (= [0 0] [(:failures gate) (:errors gate)])
      (throw (ex-info "Mutation matrix Gate must declare zero failures and errors"
                      {:error/type :gate-evidence/gate-not-clean :gate gate})))
    (when-not (= [0 0] [(:failures report) (:errors report)])
      (throw (ex-info "Mutation Gate tests failed"
                      {:error/type :gate-evidence/test-failure :actual report})))
    (when-not (= gate (select-keys report (keys gate)))
      (throw (ex-info "Mutation Gate result differs from its matrix"
                      {:error/type :gate-evidence/result-mismatch
                       :expected gate :actual report})))
    (when-not (= (count result-ids) (count (set result-ids)))
      (throw (ex-info "Mutation case was reported more than once"
                      {:error/type :gate-evidence/case-duplicate
                       :case/ids result-ids})))
    (when-not (= (set (keys expected-by-id)) (set result-ids))
      (throw (ex-info "Mutation runtime results do not cover the matrix exactly"
                      {:error/type :gate-evidence/case-coverage
                       :expected (set (keys expected-by-id))
                       :actual (set result-ids)})))
    (doseq [{:keys [id expected actual] :as result} results
            :let [case (expected-by-id id)]]
      (when-not (= [(:test/var case) (:expected case) (:expected case)]
                   [(:test/var result) expected actual])
        (throw (ex-info "Mutation runtime result does not match its matrix case"
                        {:error/type :gate-evidence/case-result-mismatch
                         :case case :actual result}))))
    report))

(defn run-mutation-matrix!
  "Runs the test set derived from a mutation matrix and verifies fail-closed,
   one-to-one runtime results for every declared case."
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
        results (atom [])
        report (binding [*mutation-case-results* results]
                 (run-vars! (distinct resolved)))]
    (validate-mutation-run! matrix report @results)))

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
