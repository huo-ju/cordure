(ns ca.jhuo.cordure.fresh-jvm-ks23
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.ks23-support :as support]))

(defn -main [journal-path]
  (let [store (journal/file-journal journal-path)
        context (support/runtime-context)
        runtime (support/open-runtime store (support/module-catalog) context)
        observable (equivalence/kernel-observable
                    (coordinator/read-kernel-state runtime) context)]
    (println (canonical/sha256 observable))
    (coordinator/close-coordinator! runtime)))
