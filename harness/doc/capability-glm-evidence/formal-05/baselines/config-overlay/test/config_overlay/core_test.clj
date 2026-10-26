(ns config-overlay.core-test
  (:require [clojure.test :refer [deftest is]]
            [config-overlay.core :as core]))

(deftest explicit-values-and-provenance
  (let [result (core/merge-configs
                [{:source "base" :data {:server {:enabled true :port 80 :note "base"}
                                       :token "secret" :workers [1 2] :retained 9}}
                 {:source "override" :data {:server {:enabled false :port 0 :note ""}
                                           :token nil :workers []}}])]
    (is (= {:server {:enabled false :port 0 :note ""}
            :token nil :workers [] :retained 9} (:config result)))
    (is (= "override" (get-in result [:sources [:server :enabled]])))
    (is (= "override" (get-in result [:sources [:token]])))
    (is (= "override" (get-in result [:sources [:server :port]])))
    (is (= "base" (get-in result [:sources [:retained]])))))

(deftest nested-map-and-vector-contract
  (let [result (core/merge-configs [{:source "a" :data {:x {:a 1 :b 2} :v [1 2]}}
                                  {:source "b" :data {:x {:a 3} :v [8]}}])]
    (is (= {:x {:a 3 :b 2} :v [8]} (:config result)))
    (is (= {[:x :a] "b" [:x :b] "a" [:v] "b"} (:sources result)))))
