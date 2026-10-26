(ns config-overlay.merge)
(defn merge-value
  "Maps merge recursively; any other value (including vectors) replaces the
   previous value outright. Vectors are leaves, never concatenated."
  [a b]
  (if (and (map? a) (map? b))
    (merge-with merge-value a b)
    b))
