(ns plugin
  (:require [clojure.string :as str]))

(def ^:private eof-sentinel (Object.))

(defn- prefixed? [s prefix]
  (and (string? s) (string? prefix) (str/starts-with? s prefix)))

(defn- clj-path? [path]
  (and (string? path) (str/ends-with? path ".clj")))

(defn- read-forms [content]
  (let [rdr (java.io.PushbackReader. (java.io.StringReader. (or content "")))]
    (binding [*read-eval* false]
      (loop [acc []]
        (let [form (read {:eof eof-sentinel} rdr)]
          (if (identical? form eof-sentinel)
            acc
            (recur (conj acc form))))))))

(defn- ns-form? [form]
  (and (seq? form) (= 'ns (first form))))

(defn- require-target [spec]
  (if (symbol? spec)
    spec
    (if (vector? spec)
      (let [s (first spec)
            n (count spec)]
        (cond
          (and (= n 1) (symbol? s)) s
          (and (= n 3) (symbol? s) (= :as (second spec)) (symbol? (nth spec 2))) s
          :else nil))
      nil)))

(defn- clause-requires [c]
  (when (and (seq? c) (= :require (first c)))
    (let [specs (mapv require-target (rest c))]
      (when-not (some nil? specs)
        specs))))

(defn- all-requires [clauses]
  (reduce (fn [acc c]
            (let [rs (clause-requires c)]
              (if (nil? rs) (reduced nil) (into acc rs))))
          []
          clauses))

(defn- parse-ns-form [form]
  (let [nm (second form)
        reqs (when (symbol? nm) (all-requires (drop 2 form)))]
    (if (and (symbol? nm) (not (nil? reqs)))
      {:namespace nm :requires reqs}
      {:error :unsupported-source})))

(defn- safe-read-forms [content]
  (try {:forms (read-forms content)}
       (catch Throwable _ {:failed true})))

(defn- analyzed-ns [path content]
  (let [res (safe-read-forms content)]
    (if (:failed res)
      {:error {:file path :code "unsupported-source"}}
      (let [ns-forms (filter ns-form? (:forms res))
            n (count ns-forms)]
        (cond
          (= n 0) {:error {:file path :code "missing-namespace"}}
          (> n 1) {:error {:file path :code "unsupported-source"}}
          :else (let [p (parse-ns-form (first ns-forms))]
                  (if (:error p)
                    {:error {:file path :code "unsupported-source"}}
                    {:path path
                     :namespace (:namespace p)
                     :requires (:requires p)})))))))

(defn- analyze-file [file]
  (let [path (:path file)]
    (if (clj-path? path)
      (analyzed-ns path (:content file))
      {:error {:file path :code "unsupported-file"}})))

(defn- duplicate-errors [analyzed]
  (loop [seen #{} items (seq (filter :namespace analyzed)) errs []]
    (if (nil? items)
      errs
      (let [a (first items)
            n (:namespace a)]
        (if (contains? seen n)
          (recur seen (next items) (conj errs {:file (:path a) :code "duplicate-namespace"}))
          (recur (conj seen n) (next items) errs))))))

(defn- dedupe-sort [violations]
  (let [deduped (reduce (fn [m v]
                          (assoc m [(:namespace v) (:dependency v)] v))
                        {}
                        violations)]
    (vec (sort-by (juxt :namespace :dependency) (vals deduped)))))

(defn- direct-violations [analyzed from-prefix to-prefix]
  (dedupe-sort
   (for [{:keys [path namespace requires]} analyzed
         :when (prefixed? (str namespace) from-prefix)
         target (distinct requires)
         :when (prefixed? (str target) to-prefix)]
     {:file path
      :namespace (str namespace)
      :dependency (str target)
      :via [(str namespace) (str target)]})))

(defn- graph-edges [analyzed]
  (reduce (fn [m a]
            (assoc m (str (:namespace a)) (vec (distinct (map str (:requires a))))))
          {}
          analyzed))

(defn- best-paths
  "Shortest paths from source to every reachable node; ties broken by the
   lexicographically smallest full namespace path. Terminates on cycles."
  [graph source]
  (loop [fixed {source [source]}
         frontier {source [source]}]
    (if (empty? frontier)
      fixed
      (let [candidates (for [[node path] frontier
                             target (get graph node)
                             :when (not (contains? fixed target))]
                         [target (conj path target)])
            best (reduce (fn [m [t p]]
                           (if (and (contains? m t)
                                    (not (neg? (compare p (get m t)))))
                             m
                             (assoc m t p)))
                         {}
                         candidates)]
        (recur (merge fixed best) best)))))

(defn- transitive-violations [analyzed from-prefix to-prefix]
  (let [graph (graph-edges analyzed)
        sources (filter #(prefixed? (str (:namespace %)) from-prefix) analyzed)]
    (dedupe-sort
     (for [src sources
           :let [paths (best-paths graph (str (:namespace src)))]
           [target vpath] paths
           :when (and (prefixed? target to-prefix)
                      (>= (count vpath) 2))]
       {:file (:path src)
        :namespace (str (:namespace src))
        :dependency target
        :via vpath}))))

(defn check [{:keys [files rule]}]
  (let [analyzed (mapv analyze-file (vec (or files [])))
        errors (keep :error analyzed)
        dups (duplicate-errors analyzed)
        all-errors (concat errors dups)
        from-prefix (:from-prefix rule)
        to-prefix (:to-prefix rule)
        reach (:reachability rule)]
    (if (seq all-errors)
      {:violations []
       :errors (vec (sort-by (juxt :file :code) all-errors))}
      {:violations (if (= :transitive reach)
                     (transitive-violations analyzed from-prefix to-prefix)
                     (direct-violations analyzed from-prefix to-prefix))})))
