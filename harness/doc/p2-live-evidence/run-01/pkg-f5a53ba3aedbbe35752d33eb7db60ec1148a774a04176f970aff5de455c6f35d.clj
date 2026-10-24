(ns plugin
  (:require [clojure.string :as str]))

(def ^:private eof-marker (Object.))

(defn- read-forms
  "Read all top-level forms from content with reader-eval disabled.
   Reader conditionals and unknown tagged literals are unsupported."
  [content]
  (let [rdr (java.io.PushbackReader.
             (java.io.StringReader. (str content)))]
    (binding [*read-eval* false
              *data-readers* {}
              *default-data-reader-fn*
              (fn [tag _] (throw (ex-info "tagged-literal" {:tag tag})))]
      (loop [acc []]
        (let [form (read {:eof eof-marker} rdr)]
          (if (identical? eof-marker form)
            acc
            (recur (conj acc form))))))))

(def ^:private invalid ::invalid)

(defn- require-clause? [clause]
  (and (seq? clause) (= :require (first clause))))

(defn- require-spec-target
  "Returns the required symbol, or ::invalid for unsupported specs."
  [spec]
  (cond
    (symbol? spec) spec
    (vector? spec)
    (let [nm (first spec)
          opts (rest spec)]
      (cond
        (not (symbol? nm)) invalid
        (empty? opts) nm
        (and (= 2 (count opts))
             (= :as (first opts))
             (symbol? (second opts))) nm
        :else invalid))
    :else invalid))

(defn- ns-form-info
  "Returns {:namespace sym :requires [sym...]}, or ::invalid."
  [form]
  (if (and (seq? form) (= 'ns (first form)))
    (if (and (<= 2 (count form)) (symbol? (second form)))
      (let [clauses (drop 2 form)]
        (if (every? require-clause? clauses)
          (let [targets (map require-spec-target (mapcat rest clauses))]
            (if (some #{invalid} targets)
              invalid
              {:namespace (second form) :requires (vec targets)}))
          invalid))
      invalid)
    invalid))

(defn- read-file
  "Returns {:namespace sym :requires [...]} or an error code string."
  [content]
  (let [forms (try (read-forms content) (catch Throwable _ invalid))]
    (if (= invalid forms)
      "unsupported-source"
      (let [ns-forms (filter #(and (seq? %) (= 'ns (first %))) forms)]
        (cond
          (empty? ns-forms) "missing-namespace"
          (> (count ns-forms) 1) "unsupported-source"
          :else (let [info (ns-form-info (first ns-forms))]
                  (if (= invalid info) "unsupported-source" info)))))))

(defn- analyse
  "Files are processed in path order; returns {:namespaces {sym info} :errors [...]}."
  [files]
  (loop [fs (sort-by :path files)
         by-ns {}
         errs []]
    (if-let [f (first fs)]
      (let [path (:path f)]
        (if-not (str/ends-with? (str path) ".clj")
          (recur (rest fs) by-ns (conj errs {:file path :code "unsupported-file"}))
          (let [info (read-file (:content f))]
            (cond
              (string? info)
              (recur (rest fs) by-ns (conj errs {:file path :code info}))

              (contains? by-ns (:namespace info))
              (recur (rest fs) by-ns (conj errs {:file path :code "duplicate-namespace"}))

              :else
              (recur (rest fs)
                     (assoc by-ns (:namespace info)
                            {:file path :requires (:requires info)})
                     errs)))))
      {:namespaces by-ns :errors errs})))

(defn- deps-of [namespaces node]
  (mapv str (:requires (get namespaces (symbol node) {}))))

(defn- best-paths
  "Breadth-first shortest paths from start, ties broken by lexicographically
   smallest full namespace path. Unknown nodes are terminal; cycles terminate."
  [namespaces start]
  (let [start (str start)]
    (loop [layer {start [start]}
           result {start [start]}]
      (if (empty? layer)
        result
        (let [next-layer
              (reduce-kv
               (fn [acc node path]
                 (reduce (fn [acc dep]
                           (if (contains? result dep)
                             acc
                             (let [p (conj path dep)]
                               (if (contains? acc dep)
                                 (assoc acc dep (if (neg? (compare p (get acc dep)))
                                                  p
                                                  (get acc dep)))
                                 (assoc acc dep p)))))
                         acc
                         (deps-of namespaces node)))
               {}
               layer)]
          (recur next-layer (merge result next-layer)))))))

(defn- finalize [violations]
  (->> violations
       (reduce (fn [acc v]
                 (let [k [(:namespace v) (:dependency v)]]
                   (if-let [cur (get acc k)]
                     (assoc acc k (if (neg? (compare (:via v) (:via cur))) v cur))
                     (assoc acc k v))))
               {})
       vals
       (sort-by (juxt :namespace :dependency))
       vec))

(defn- direct-violations [namespaces rule]
  (let [fp (str (or (:from-prefix rule) ""))
        tp (str (or (:to-prefix rule) ""))]
    (for [[nm info] namespaces
          :when (str/starts-with? (str nm) fp)
          target (distinct (:requires info))
          :let [target (str target)]
          :when (str/starts-with? target tp)]
      {:file (:file info)
       :namespace (str nm)
       :dependency target
       :via [(str nm) target]})))

(defn- transitive-violations [namespaces rule]
  (let [fp (str (or (:from-prefix rule) ""))
        tp (str (or (:to-prefix rule) ""))]
    (for [[nm info] namespaces
          :when (str/starts-with? (str nm) fp)
          [target path] (best-paths namespaces nm)
          :when (and (not= target (str nm))
                     (str/starts-with? (str target) tp))]
      {:file (:file info)
       :namespace (str nm)
       :dependency (str target)
       :via (mapv str path)})))

(defn check [{:keys [files rule]}]
  (let [{:keys [namespaces errors]} (analyse (or files []))]
    (if (seq errors)
      {:violations []
       :errors (vec (sort-by (juxt :file :code) errors))}
      {:violations
       (finalize (if (= :transitive (get rule :reachability))
                   (transitive-violations namespaces rule)
                   (direct-violations namespaces rule)))})))
