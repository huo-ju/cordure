(ns config-overlay.merge)

(defn merge-value [base overlay]
  (if (and (map? base) (map? overlay))
    (merge-with merge-value base overlay)
    (or overlay base)))
