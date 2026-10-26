(ns config-overlay.core
  (:require [clojure.edn :as edn]
            [config-overlay.merge :as merge]
            [config-overlay.trace :as trace]))

(defn merge-configs [layers]
  (reduce (fn [{:keys [config sources]} {:keys [source data]}]
            (let [merged (merge/merge-value config data)]
              {:config merged :sources (trace/sources sources data merged source)}))
          {:config {} :sources {}} layers))

(defn -main [& paths]
  (prn (merge-configs (mapv (fn [path] {:source path :data (edn/read-string (slurp path))}) paths))))
