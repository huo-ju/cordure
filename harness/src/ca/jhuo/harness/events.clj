(ns ca.jhuo.harness.events
  "Best-effort edge observers. They cannot change committed execution facts.")

(defn notify! [observer event]
  (when observer
    (try (observer event)
         (catch Exception _ nil))))
