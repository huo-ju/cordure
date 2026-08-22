(ns kernel-round-3-mutation-gate
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.gate-evidence :as gate-evidence]
            [clojure.edn :as edn]))

(def matrix-path "doc/evidence/kernel-simplification-round-3-mutations.edn")

(let [matrix (edn/read-string (slurp matrix-path))]
  (canonical/assert-content-id! :kernel-simplification-round-3-mutation-matrix
                                :evidence/id matrix)
  (prn (gate-evidence/run-mutation-matrix! matrix)))

(shutdown-agents)
