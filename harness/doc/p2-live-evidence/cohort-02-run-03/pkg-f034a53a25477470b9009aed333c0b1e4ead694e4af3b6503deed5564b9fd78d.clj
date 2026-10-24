(ns plugin
  (:require [clojure.string :as str]))

(def ^:private eof-sentinel (Object.))

(defn- prefixed?
  "Literal string starts-with matching; never regexes."
  [s prefix]
  (and (string? s) (string? prefix) (str/starts-with? s prefix)))

(defn- clj-path?
  [path]
  (and (string? path) (str/ends-with? path ".clj")))

(defn- read-forms
  "Read every top-level form with reader-eval disabled.
  Unknown tagged literals and reader conditionals throw."
  [content]
  (let [rdr (java.io.PushbackReader. (java.io.StringReader. (or content "")))]
    (binding [*read-eval* false]
      (loop [acc []]
        (let [form (read {:eof eof-sentinel} rdr)]
          (if (identical? form eof-sentinel)
            acc
            (recur (conj acc form))))))))

(defn- ns-form?
  [form]
  (and (seq? form) (= 'ns (first form)) (not (nil? (first form)))))

(defn- require-target
  "Parse one supported require spec: sym | [sym] | [sym :as alias]."
  [spec]
  (cond
    (symbol? spec) spec

    (vector? spec)
    (let [s (first spec)]
      (cond
        (and (= 1 (count spec)) (symbol? s)) s
        (and (= 3 (count spec))
             (symbol? s)
             (= :as (second spec))
             (symbol? (nth spec 2))) s
        :else nil))

    :else nil))

(defn- parse-ns-form
  "Returns {:namespace sym :requires [sym ...]} or {:error :unsupported-source}."
  [form]
  (let [nm (second form)
        clauses (drop 2 form)]
    (if-not (symbol? nm)
      {:error :unsupported-source}
      (loop [clauses (seq clauses)
             reqs []]
        (if (nil? clauses)
          {:namespace nm :requires reqs}
          (let [c (first clauses)]
            (if-not (and (seq? c) (= :require (first c)))
              {:error :unsupported-source}
              (let [specs (mapv require-target (rest c))]
                (if (some nil? specs)
                  {:error :unsupported-source}
                  (recur (next clauses) (into reqs specs)))))))))))

(defn- analyze-file
  "Returns {:path p :namespace sym :requires [sym]} or {:error {:file p :code c}}."
  [file]
  (let [path (:path file)]
    (if-not (clj-path? path)
      {:error {:file path :code "unsupported-file"}}
      (let [forms (try
                    {:ok (read-forms (:content file))}
                    (catch Throwable _ {:failed true}))]
        (if (:failed forms)
          {:error {:file path :code "unsupported-source"}}
          (let [ns-forms (filter ns-form? (:ok forms))]
            (cond
              (empty? ns-forms)
              {:error {:file path :code "missing-namespace"}}

              (> (count ns-forms) 1)
              {:error {:file path :code "unsupported-source"}}

              :else
              (let [parsed (parse-ns-form (first ns-forms))]
                (if (:error parsed)
                  {:error {:file path :code "unsupported-source"}}
                  {:path path
                   :namespace (:namespace parsed)
                   :requires (:requires parsed)}))))))))

(defn- duplicate-errors
  "Walk analyzed files in path order; later duplicate declarations are errors."
  [analyzed]
  (loop [seen #{} items (seq analyzed) errs []]
    (if (nil? items)
      errs
      (let [a (first items)
            n (:namespace a)]
        (if (contains? seen n)
          (recur seen (next items) (conj errs {:file (:path a) :code "duplicate-namespace"}))
          (recur (conj seen n) (next items) errs))))))

(defn- direct-violations
  [analyzed from-prefix to-prefix]
  (let [edges (for [{:keys [path namespace requires]} analyzed
                    :when (prefixed? (str namespace) from-prefix)
                    target (distinct requires)
                    :when (prefixed? (str target) to-prefix)]
                {:file path
                 :namespace (str namespace)
                 :dependency (str target)
                 :via [(str namespace) (str target)]})
        deduped (vals (reduce (fn [m v]
                                (assoc m [(:namespace v) (:dependency v)] v))
                              {}
                              edges))]
    (vec (sort-by (juxt :namespace :dependency) deduped))))

(defn check
  "Pure checker entry. files: [{:path string :content string}], rule with
  :from-prefix, :to-prefix and :reachability (:direct supported here)."
  [{:keys [files rule]}]
  (let [files (vec (or files []))
        analyzed (mapv analyze-file files)
        errors (keep :error analyzed)]
    (if (seq errors)
      {:violations []
       :errors (vec (sort-by (juxt :file :code) errors))}
      (let [dups (duplicate-errors analyzed)]
        (if (seq dups)
          {:violations []
           :errors (vec (sort-by (juxt :file :code) dups))}
          {:violations (direct-violations analyzed
                                          (:from-prefix rule)
                                          (:to-prefix rule))})))))
