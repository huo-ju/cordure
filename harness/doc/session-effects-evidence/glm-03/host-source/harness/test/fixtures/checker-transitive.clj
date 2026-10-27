;; The persisted package is always plugin.clj; this fixture names its version.
#_{:clj-kondo/ignore [:namespace-name-mismatch]}
(ns plugin
  (:require [clojure.string :as str]))

(defn- dependency [item]
  (cond
    (symbol? item) (str item)
    (and (vector? item) (symbol? (first item))
         (or (= 1 (count item))
             (and (= 3 (count item)) (= :as (second item)) (symbol? (nth item 2)))))
    (str (first item))
    :else (throw (ex-info "unsupported require" {}))))

(defn- parse-source [{:keys [path content]}]
  (if-not (str/ends-with? path ".clj")
    {:error {:file path :code "unsupported-file"}}
    (try
      (with-open [reader (java.io.PushbackReader. (java.io.StringReader. content))]
        (let [eof (Object.)
              forms (binding [*read-eval* false *data-readers* {}
                              *default-data-reader-fn* (fn [_ _] (throw (Exception. "tag")))]
                      (loop [out []]
                        (let [form (read {:eof eof} reader)]
                          (if (identical? form eof) out (recur (conj out form))))))
              namespaces (filter #(and (seq? %) (= 'ns (first %))) forms)]
          (when (some #(not (or (nil? %) (boolean? %) (string? %) (number? %)
                               (symbol? %) (keyword? %) (char? %) (coll? %)))
                      (tree-seq coll? seq forms))
            (throw (Exception. "unsupported literal")))
          (cond
            (empty? namespaces) {:error {:file path :code "missing-namespace"}}
            (not= 1 (count namespaces)) {:error {:file path :code "unsupported-source"}}
            :else
            (let [[_ name & clauses] (first namespaces)
                  clauses (if (string? (first clauses)) (next clauses) clauses)
                  clauses (if (map? (first clauses)) (next clauses) clauses)]
              (when-not (symbol? name) (throw (Exception. "name")))
              (when-not (every? #(and (seq? %) (= :require (first %))) clauses)
                (throw (Exception. "clause")))
              {:file path :name (str name) :dependencies (vec (distinct (map dependency (mapcat rest clauses))))}))))
      (catch Exception _ {:error {:file path :code "unsupported-source"}}))))

(defn- reachable [nodes origin]
  (loop [queue (conj clojure.lang.PersistentQueue/EMPTY [origin]) known {origin [origin]}]
    (if-let [path (peek queue)]
      (let [neighbors (remove #(contains? known %) (sort (get-in nodes [(last path) :dependencies])))
            paths (mapv #(conj path %) neighbors)]
        (recur (into (pop queue) paths)
               (into known (map (fn [p] [(last p) p]) paths))))
      (dissoc known origin))))

(defn check [{:keys [files rule]}]
  (let [{:keys [nodes errors]}
        (reduce (fn [{:keys [nodes] :as out} file]
                  (let [parsed (parse-source file)]
                    (cond
                      (:error parsed) (update out :errors conj (:error parsed))
                      (contains? nodes (:name parsed))
                      (update out :errors conj {:file (:path file) :code "duplicate-namespace"})
                      :else (assoc-in out [:nodes (:name parsed)] parsed))))
                {:nodes {} :errors []} (sort-by :path files))]
    (if (seq errors)
      {:violations [] :errors (vec (sort-by (juxt :file :code) errors))}
      {:violations
       (vec (for [[name node] (sort-by key nodes)
                  :when (str/starts-with? name (:from-prefix rule))
                  [target path] (sort-by key
                                        (if (= :transitive (:reachability rule))
                                          (reachable nodes name)
                                          (into {} (map #(vector % [name %]) (:dependencies node)))))
                  :when (str/starts-with? target (:to-prefix rule))]
              {:file (:file node) :namespace name :dependency target :via path}))})))
