(ns plugin
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Reading
;; ---------------------------------------------------------------------------

(def ^:private eof-marker (Object.))

(defn- read-forms
  "Read every top-level form from content using the Clojure reader with
  reader-eval disabled. Returns a vector of forms, or ::read-error."
  [content]
  (try
    (let [rdr (java.io.PushbackReader.
                (java.io.StringReader. (str content)))]
      (binding [*read-eval* false]
        (loop [forms []]
          (let [form (read {:eof eof-marker} rdr)]
            (if (identical? form eof-marker)
              forms
              (recur (conj forms form)))))))
    (catch Throwable _ ::read-error)))

;; ---------------------------------------------------------------------------
;; ns declaration parsing
;; ---------------------------------------------------------------------------

(defn- ns-form? [form]
  (and (seq? form) (= 'ns (first form))))

(defn- parse-require-spec
  "Returns a vector of target symbols, or ::unsupported."
  [c]
  (cond
    (symbol? c) [c]
    (vector? c)
    (cond
      (and (= 1 (count c)) (symbol? (nth c 0))) [(nth c 0)]
      (and (= 3 (count c))
           (symbol? (nth c 0))
           (= :as (nth c 1))
           (symbol? (nth c 2))) [(nth c 0)]
      :else ::unsupported)
    :else ::unsupported))

(defn- parse-ns-form
  "Returns {:ns symbol :requires [symbol ...]} or ::unsupported."
  [form]
  (let [nm (second form)]
    (if-not (symbol? nm)
      ::unsupported
      (loop [clauses (drop 2 form)
             requires []]
        (if (seq clauses)
          (let [c (first clauses)]
            (if (and (seq? c) (= :require (first c)))
              (let [parsed (mapv parse-require-spec (rest c))]
                (if (some #(= ::unsupported %) parsed)
                  ::unsupported
                  (recur (rest clauses)
                         (into requires (mapcat identity parsed)))))
              ::unsupported))
          {:ns nm :requires (vec requires)})))))

;; ---------------------------------------------------------------------------
;; Per-file analysis
;; ---------------------------------------------------------------------------

(defn- clj-path? [path]
  (and (string? path) (str/ends-with? path ".clj")))

(defn- analyze-file [f]
  (let [path (:path f)
        content (:content f)]
    (if-not (clj-path? path)
      {:error {:file path :code "unsupported-file"}}
      (let [forms (read-forms content)]
        (if (= ::read-error forms)
          {:error {:file path :code "unsupported-source"}}
          (let [ns-forms (filter ns-form? forms)]
            (cond
              (empty? ns-forms)
              {:error {:file path :code "missing-namespace"}}

              (> (count ns-forms) 1)
              {:error {:file path :code "unsupported-source"}}

              :else
              (let [parsed (parse-ns-form (first ns-forms))]
                (if (= ::unsupported parsed)
                  {:error {:file path :code "unsupported-source"}}
                  {:path path
                   :ns (:ns parsed)
                   :requires (:requires parsed)})))))))))

(defn- duplicate-errors
  "Report duplicate-namespace on the later file in path order."
  [entries]
  (loop [es entries
         seen #{}
         errors []]
    (if (empty? es)
      errors
      (let [e (first es)
            n (:ns e)]
        (if (contains? seen n)
          (recur (rest es) seen
                 (conj errors {:file (:path e) :code "duplicate-namespace"}))
          (recur (rest es) (conj seen n) errors))))))

;; ---------------------------------------------------------------------------
;; Dependency graph helpers
;; ---------------------------------------------------------------------------

(defn- build-graph [entries]
  (reduce (fn [g e]
            (update g (:ns e) (fnil into #{}) (:requires e)))
          {}
          entries))

(defn- shortest-paths
  "BFS from start; returns a map of reachable namespace -> shortest path.
  Neighbours are expanded in name-sorted order so, among equal-length paths,
  the lexicographically smallest full namespace path wins. Cycles terminate
  because every namespace is recorded once, and start never re-enters."
  [graph start]
  (loop [queue (conj clojure.lang.PersistentQueue/EMPTY [start])
         seen #{start}
         result {}]
    (if (empty? queue)
      result
      (let [path (peek queue)
            node (peek path)
            new-paths (for [n (sort-by str (get graph node []))
                            :when (not (contains? seen n))]
                        (conj path n))]
        (recur (into (pop queue) new-paths)
               (into seen (map peek new-paths))
               (reduce (fn [m p] (assoc m (peek p) p)) result new-paths))))))

;; ---------------------------------------------------------------------------
;; Violation assembly
;; ---------------------------------------------------------------------------

(defn- dedupe-and-sort [violations]
  (->> violations
       (reduce (fn [acc v]
                 (assoc acc [(:namespace v) (:dependency v)] v))
               {})
       vals
       (sort-by (juxt :namespace :dependency))
       vec))

(defn- direct-violations [entries from-prefix to-prefix]
  (for [e entries
        :when (str/starts-with? (str (:ns e)) from-prefix)
        target (:requires e)
        :when (str/starts-with? (str target) to-prefix)]
    {:file (:path e)
     :namespace (str (:ns e))
     :dependency (str target)
     :via [(str (:ns e)) (str target)]}))

(defn- transitive-violations [entries graph from-prefix to-prefix]
  (for [e entries
        :when (str/starts-with? (str (:ns e)) from-prefix)
        [target path] (shortest-paths graph (:ns e))
        :when (str/starts-with? (str target) to-prefix)]
    {:file (:path e)
     :namespace (str (:ns e))
     :dependency (str target)
     :via (mapv str path)}))

;; ---------------------------------------------------------------------------
;; Entry point
;; ---------------------------------------------------------------------------

(defn check [{:keys [files rule]}]
  (let [files (vec (sort-by :path (or files [])))
        analyzed (mapv analyze-file files)
        entries (vec (remove :error analyzed))
        errors (->> (concat (keep :error analyzed)
                            (duplicate-errors entries))
                    (sort-by (juxt :file :code))
                    vec)]
    (if (seq errors)
      {:violations [] :errors errors}
      (let [from-prefix (str (:from-prefix rule))
            to-prefix (str (:to-prefix rule))
            reachability (:reachability rule)
            transitive? (= (some-> reachability name) "transitive")
            graph (build-graph entries)
            violations (if transitive?
                         (transitive-violations entries graph from-prefix to-prefix)
                         (direct-violations entries from-prefix to-prefix))]
        {:violations (dedupe-and-sort violations)}))))
