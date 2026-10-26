(ns config-overlay.merge)
(defn merge-value [a b] (if (and (map? a) (map? b)) (merge-with merge-value a b) b))
