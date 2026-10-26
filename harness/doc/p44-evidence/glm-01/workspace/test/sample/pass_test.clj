(ns sample.pass-test (:require [clojure.test :refer [deftest is]]))
(deftest numbers (is (= 4 (* 2 2))) (is (= false (not true))))
(deftest empty-value (is (empty? [])))
