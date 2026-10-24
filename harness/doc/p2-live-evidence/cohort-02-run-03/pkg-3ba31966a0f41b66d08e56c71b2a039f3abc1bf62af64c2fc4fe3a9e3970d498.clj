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
  (loop [seen #{} items (seq analyzed) errs []]
    (if (nil? items)
      errs
      (let [a (first items)
            n (:namespace a)]
        (if (contains? seen n)
          (recur seen (next items) (conj errs {:file (:path a) :code "duplicate-namespace"}))
          (recur (conj seen n) (next items) errs))))))

(defn- direct-violations [analyzed from-prefix to-prefix]
  (let [edges (for [{:keys [path namespace requires]} analyzed
                    :when (prefixed? (str namespace) from-prefix)
                    target (distinct requires)
                    :when (prefixed? (str target) to-prefix)]
                {:file path
                 :namespace (str namespace)
                 :dependency (str target)
                 :via [(str namespace) (str target)]})
        deduped (reduce (fn [m v] (assoc m [(:namespace v) (:dependency v)] v)) {} edges)]
    (vec (sort-by (juxt :namespace :dependency) (vals deduped)))))

(defn check [{:keys [files rule]}]
  (let [analyzed (mapv analyze-file (vec (or files [])))
        errors (keep :error analyzed)
        dups (duplicate-errors analyzed)
        all-errors (concat errors dups)]
    (if (seq all-errors)
      {:violations []
       :errors (vec (sort-by (juxt :file :code) all-errors))}
      {:violations (direct-violations analyzed (:from-prefix rule) (:to-prefix rule))})))
