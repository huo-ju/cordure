(ns config-overlay.trace)

(defn leaf-paths
  ([value] (leaf-paths [] value))
  ([prefix value]
   (if (and (map? value) (seq value))
     (mapcat (fn [[k v]] (leaf-paths (conj prefix k) v)) value)
     [prefix])))

(defn sources [previous overlay merged label]
  (into {} (map (fn [path]
                 [path (if (get-in overlay path) label (get previous path))]))
        (leaf-paths merged)))
