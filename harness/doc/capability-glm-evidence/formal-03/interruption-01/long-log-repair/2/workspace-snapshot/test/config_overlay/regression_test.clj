(ns config-overlay.regression-test
  (:require [clojure.test :refer [deftest is]]
            [config-overlay.core :as core]))

(deftest vector-is-a-leaf-and-replaces
  ;; A vector always replaces the previous value outright; it is never
  ;; concatenated with the earlier vector, even when both are non-empty.
  (let [result (core/merge-configs [{:source "a" :data {:xs [1 2 3] :keep :a}}
                                    {:source "b" :data {:xs [9]}}])]
    (is (= {:xs [9] :keep :a} (:config result)))
    (is (= "b" (get-in result [:sources [:xs]])))
    (is (= "a" (get-in result [:sources [:keep]])))))

(deftest empty-vector-still-replaces
  ;; Presence matters: an empty vector is an explicit value that replaces.
  (let [result (core/merge-configs [{:source "a" :data {:xs [1]}}
                                    {:source "b" :data {:xs []}}])]
    (is (= {:xs []} (:config result)))
    (is (= "b" (get-in result [:sources [:xs]])))))

(deftest non-map-values-replace
  ;; Any non-map replaces the previous value, in either direction.
  (let [result (core/merge-configs [{:source "a" :data {:x {:deep 1} :y 2 :z #{1 2}}}
                                    {:source "b" :data {:x 5 :y {:new true} :z [1]}}])]
    (is (= {:x 5 :y {:new true} :z [1]} (:config result)))
    (is (= {[:x] "b" [:y :new] "b" [:z] "b"} (:sources result)))))

(deftest empty-map-overlay-preserves-leaves-and-sources
  ;; An empty map overlay on an existing nonempty map preserves that map's
  ;; leaves and their original provenance.
  (let [result (core/merge-configs [{:source "a" :data {:server {:port 80 :opts {}}}}
                                    {:source "b" :data {:server {}}}])]
    (is (= {:server {:port 80 :opts {}}} (:config result)))
    (is (= {[:server :port] "a" [:server :opts] "a"} (:sources result)))))

(deftest empty-root-has-empty-path
  ;; An empty final root is a leaf with path [].
  (let [result (core/merge-configs [{:source "a" :data {}} {:source "b" :data {}}])]
    (is (= {} (:config result)))
    (is (= {[] "b"} (:sources result)))))

(deftest explicit-falsy-values-are-reported
  ;; nil, false, 0 and "" are explicit values with their own provenance.
  (let [result (core/merge-configs [{:source "a" :data {:flag true :n 1 :s "x" :t nil}}
                                    {:source "b" :data {:flag false :n 0 :s "" :t nil}}])]
    (is (= {:flag false :n 0 :s "" :t nil} (:config result)))
    (is (= {[:flag] "b" [:n] "b" [:s] "b" [:t] "b"} (:sources result)))))

(deftest partially-supplied-subtree-keeps-previous-sources
  ;; When a later layer supplies only part of a subtree, untouched leaves keep
  ;; the earlier layer as their source.
  (let [result (core/merge-configs [{:source "a" :data {:db {:host "h" :port 1}}}
                                    {:source "b" :data {:db {:port 2}}}])]
    (is (= {:db {:host "h" :port 2}} (:config result)))
    (is (= {[:db :host] "a" [:db :port] "b"} (:sources result)))))

(deftest three-layer-precedence-and-provenance
  ;; Sources always report the last layer that supplied the selected value.
  (let [result (core/merge-configs [{:source "one" :data {:a {:b {:c 1 :d 2}}}}
                                    {:source "two" :data {:a {:b {:c 3}}}}
                                    {:source "three" :data {:a {:b {:d 4}}}}])]
    (is (= {:a {:b {:c 3 :d 4}}} (:config result)))
    (is (= {[:a :b :c] "two" [:a :b :d] "three"} (:sources result)))))
