(ns sample.fail-test (:require [clojure.test :refer [deftest is]]))
(deftest intentional-failure (is (= 5 (* 2 2))))
