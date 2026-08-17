(ns ca.jhuo.cordure.merkle
  "Persistent SHA-256 radix trie used for incremental Contribution indexes."
  (:require [ca.jhuo.cordure.canonical :as canonical]))

(def empty-tree
  ;; Must be the fixed point produced by rehash for an empty node; otherwise an
  ;; add/remove round trip leaks a distinct hash despite identical content.
  {:hash (canonical/sha256 {:children {}}) :children {}})

(defn- rehash [node]
  (let [semantic (cond-> {:children (into (sorted-map)
                                          (map (fn [[k child]] [k (:hash child)]))
                                          (:children node))}
                   (contains? node :value) (assoc :value (:value node)))]
    (assoc node :hash (canonical/sha256 semantic))))

(defn- path-for [key] (seq (canonical/sha256 key)))

(defn- assoc-path [node path value]
  (if-let [segment (first path)]
    (rehash (assoc-in node [:children segment]
                      (assoc-path (get-in node [:children segment] empty-tree)
                                  (next path) value)))
    (rehash (assoc node :key (:contribution/id value) :value value))))

(defn assoc-leaf [tree key value]
  (assoc-path (or tree empty-tree) (path-for key) value))

(defn- dissoc-path [node path]
  (if-let [segment (first path)]
    (if-let [child (get-in node [:children segment])]
      (let [next-child (dissoc-path child (next path))
            next-node (if (and (empty? (:children next-child))
                               (not (contains? next-child :value)))
                        (update node :children dissoc segment)
                        (assoc-in node [:children segment] next-child))]
        (rehash next-node))
      node)
    (rehash (dissoc node :key :value))))

(defn dissoc-leaf [tree key]
  (dissoc-path (or tree empty-tree) (path-for key)))

(defn get-leaf [tree key]
  (loop [node tree path (path-for key)]
    (if-let [segment (first path)]
      (when-let [child (get-in node [:children segment])]
        (recur child (next path)))
      (when (= key (:key node)) (:value node)))))

(defn leaves [tree]
  (letfn [(walk [node]
            (concat (when (contains? node :value) [(:value node)])
                    (mapcat (comp walk val) (:children node))))]
    (vec (walk tree))))

(defn from-entries [entries]
  (reduce (fn [tree entry]
            (assoc-leaf tree (:contribution/id entry) entry))
          empty-tree entries))
