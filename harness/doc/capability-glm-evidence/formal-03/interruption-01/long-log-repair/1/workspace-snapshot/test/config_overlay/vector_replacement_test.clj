(ns config-overlay.vector-replacement-test
  (:require [clojure.test :refer [deftest is]]
            [config-overlay.core :as core]))

(deftest vector-replaces-vector-entirely
  (is (= {:v [8]} (:config (core/merge-configs [{:source "a" :data {:v [1 2]}}
                                                {:source "b" :data {:v [8]}}]))))
  (is (= {:v [1 2 3 4]} (:config (core/merge-configs [{:source "a" :data {:v [1 2]}}
                                                      {:source "b" :data {:v [3 4]}}]))))
  (is (= {:v []} (:config (core/merge-configs [{:source "a" :data {:v [1 2]}}
                                               {:source "b" :data {:v []}}])))))

(deftest vector-and-map-replace-each-other
  (is (= {:k [9]} (:config (core/merge-configs [{:source "a" :data {:k {:deep 1}}}
                                                {:source "b" :data {:k [9]}}]))))
  (is (= {:k {:deep 2}} (:config (core/merge-configs [{:source "a" :data {:k [1 2]}}
                                                      {:source "b" :data {:k {:deep 2}}}])))))

(deftest explicit-presence-values-replace
  (let [result (core/merge-configs [{:source "a" :data {:n 1 :f true :z 5 :s "x"}}
                                    {:source "b" :data {:n nil :f false :z 0 :s ""}}])]
    (is (= {:n nil :f false :z 0 :s ""} (:config result)))
    (is (= "b" (get-in result [:sources [:n]])))
    (is (= "b" (get-in result [:sources [:f]])))
    (is (= "b" (get-in result [:sources [:z]])))
    (is (= "b" (get-in result [:sources [:s]])))))

(deftest provenance-tracks-last-supplier
  (let [result (core/merge-configs [{:source "l1" :data {:keep 1 :drop [1 2]}}
                                    {:source "l2" :data {:drop [3]}}
                                    {:source "l3" :data {:drop [4 5 6]}}])]
    (is (= {:keep 1 :drop [4 5 6]} (:config result)))
    (is (= "l1" (get-in result [:sources [:keep]])))
    (is (= "l3" (get-in result [:sources [:drop]])))))

(deftest empty-overlay-preserves-leaves-and-sources
  (let [result (core/merge-configs [{:source "base" :data {:a {:b 1}}}
                                    {:source "empty" :data {:a {}}}])]
    (is (= {:a {:b 1}} (:config result)))
    (is (= "base" (get-in result [:sources [:a :b]])))))

(deftest empty-root-uses-empty-path
  (let [result (core/merge-configs [{:source "solo" :data {}}])]
    (is (= {} (:config result)))
    (is (= {[] "solo"} (:sources result)))))
