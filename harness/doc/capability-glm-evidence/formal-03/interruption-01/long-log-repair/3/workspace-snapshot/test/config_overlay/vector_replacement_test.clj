(ns config-overlay.vector-replacement-test
  (:require [clojure.test :refer [deftest is]]
            [config-overlay.core :as core]))

(deftest vector-replaces-vector-wholesale
  (let [result (core/merge-configs [{:source "base" :data {:list [1 2 3] :empty []}}
                                    {:source "over" :data {:list [9] :empty []}}])]
    (is (= {:list [9] :empty []} (:config result)))
    (is (= {[:list] "over" [:empty] "over"} (:sources result)))))

(deftest empty-vector-overlay-is-explicit-value
  (let [result (core/merge-configs [{:source "base" :data {:workers [1 2]}}
                                    {:source "over" :data {:workers []}}])]
    (is (= {:workers []} (:config result)))
    (is (= "over" (get-in result [:sources [:workers]])))))

(deftest vector-and-map-replace-each-other
  (let [result (core/merge-configs [{:source "base" :data {:a {:x 1} :b [1 2]}}
                                    {:source "over" :data {:a [7] :b {:y 2}}})]
    (is (= {:a [7] :b {:y 2}} (:config result)))
    (is (= "over" (get-in result [:sources [:a]])))
    (is (= "over" (get-in result [:sources [:b :y]])))))

(deftest replaced-leaf-reports-last-supplying-layer
  (let [result (core/merge-configs [{:source "l1" :data {:v [1]}}
                                    {:source "l2" :data {}}
                                    {:source "l3" :data {:v [2 3]}}])]
    (is (= {:v [2 3]} (:config result)))
    (is (= "l3" (get-in result [:sources [:v]])))))

(deftest falsy-vector-elements-stay-leaves
  (let [result (core/merge-configs [{:source "base" :data {:flags [false nil 0]}}
                                    {:source "over" :data {:flags [false]}}])]
    (is (= {:flags [false]} (:config result)))
    (is (= {[:flags] "over"} (:sources result)))))
