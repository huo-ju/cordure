(ns config-overlay.merge)
(defn merge-value [a b] (cond (and (map? a) (map? b)) (merge-with merge-value a b) (and (vector? a) (vector? b)) (into a b) :else b))
