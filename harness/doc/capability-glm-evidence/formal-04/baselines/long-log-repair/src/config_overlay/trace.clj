(ns config-overlay.trace)

(defn leaf-paths
  ([value] (leaf-paths [] value))
  ([prefix value]
   (if (and (map? value) (seq value))
     (mapcat (fn [[k v]] (leaf-paths (conj prefix k) v)) value)
     [prefix])))

(defn supplied? [v path] (if (empty? path) true (and (map? v) (contains? v (first path)) (supplied? (get v (first path)) (rest path)))))

(defn sources [previous overlay merged label]
  (into {} (map (fn [path]
                 [path (if (supplied? overlay path) label (get previous path))]))
        (leaf-paths merged)))
