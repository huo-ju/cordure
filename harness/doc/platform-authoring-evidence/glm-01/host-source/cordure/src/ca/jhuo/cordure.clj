(ns ca.jhuo.cordure
  "Public API for the v0.4 functional kernel."
  (:require [ca.jhuo.cordure.functional.compiler :as compiler]
            [ca.jhuo.cordure.functional.evaluator :as evaluator]
            [ca.jhuo.cordure.functional.refold :as refold]
            [ca.jhuo.cordure.functional.runtime :as runtime]))

(def compile-program compiler/compile-program)
(def run evaluator/run)
(def refold refold/refold)
(def prepare-runtime runtime/prepare-runtime)
(def run-runtime runtime/run-runtime)
