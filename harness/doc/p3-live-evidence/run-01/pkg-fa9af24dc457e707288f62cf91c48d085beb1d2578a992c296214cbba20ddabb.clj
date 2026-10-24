(ns plugin
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Reading: declarations only, reader-eval disabled, never evaluate source
;; ---------------------------------------------------------------------------

(def ^:private eof ::eof)

(defn- read-forms [content]
  (let [rdr (java.io.PushbackReader.
             (java.io.StringReader. (str content)))]
    (binding [*read-eval* false
              *data-readers* {}
              *default-data-reader-fn*
              (fn [tag _] (throw (ex-info "unsupported tagged literal" {:tag tag})))]
      (loop [acc []]
        (let [form (read {:eof eof :read-cond :preserve} rdr)]
          (if (identical? form eof)
            acc
            (recur (conj acc form))))))))

(defn- unsupported-form? [form]
  (cond
    (instance? clojure.lang.ReaderConditional form) true
    (instance? clojure.lang.TaggedLiteral form) true
    (seq? form) (boolean (some unsupported-form? form))
    (vector? form) (boolean (some unsupported-form? form))
    (set? form) (boolean (some unsupported-form? form))
    (map? form) (boolean (or (some unsupported-form? (keys form))
                             (some unsupported-form? (vals form))))
    :else false))

(defn- starts-with? [s prefix]
  (and (string? s) (string? prefix) (.startsWith ^String s ^String prefix)))

;; ---------------------------------------------------------------------------
;; ns declaration parsing
;; ---------------------------------------------------------------------------

(defn- ns-form? [form]
  (and (seq? form)
       (symbol? (first form))
       (= "ns" (name (first form)))
       (or (nil? (namespace (first form)))
           (= "clojure.core" (namespace (first form))))))

(defn- parse-require-spec [spec]
  (cond
    (symbol? spec)
    [{:ns (str spec) :alias nil}]

    (vector? spec)
    (let [v (vec spec)]
      (cond
        (and (= 1 (count v)) (symbol? (nth v 0)))
        [{:ns (str (nth v 0)) :alias nil}]

        (and (= 3 (count v))
             (symbol? (nth v 0))
             (= :as (nth v 1))
             (symbol? (nth v 2)))
        [{:ns (str (nth v 0)) :alias nil}]

        :else
        (throw (ex-info "unsupported require spec" {}))))

    :else
    (throw (ex-info "unsupported require spec" {}))))

(defn- parse-ns-decl [form]
  (let [[_ ns-sym & body] form]
    (when-not (symbol? ns-sym)
      (throw (ex-info "namespace name must be a symbol" {})))
    (let [body (if (string? (first body)) (rest body) body)
          body (if (map? (first body)) (rest body) body)]
      {:namespace (str ns-sym)
       :requires
       (->> body
            (mapcat
             (fn [clause]
               (if (and (seq? clause) (= :require (first clause)))
                 (mapcat parse-require-spec (rest clause))
                 (throw (ex-info "unsupported ns clause" {})))))
            vec)})))

(defn- parse-file [{:keys [path content] :as file}]
  (try
    (cond
      (not (and (map? file) (string? path)))
      {:file (str path) :code "unsupported-file"}

      (not (.endsWith ^String path ".clj"))
      {:file path :code "unsupported-file"}

      :else
      (let [forms (read-forms content)
            _ (when (some unsupported-form? forms)
                (throw (ex-info "unsupported reader form" {})))
            ns-forms (filterv ns-form? forms)]
        (cond
          (empty? ns-forms)
          {:file path :code "missing-namespace"}

          (> (count ns-forms) 1)
          {:file path :code "unsupported-source"}

          :else
          (let [decl (parse-ns-decl (first ns-forms))]
            {:file path
             :namespace (:namespace decl)
             :requires (:requires decl)}))))
    (catch Throwable _
      {:file (str path) :code "unsupported-source"})))

(defn- mark-duplicates [parsed]
  (loop [xs parsed
         seen #{}
         acc []]
    (if-let [x (first xs)]
      (cond
        (:code x)
        (recur (rest xs) seen (conj acc x))

        (contains? seen (:namespace x))
        (recur (rest xs) seen
               (conj acc {:file (:file x) :code "duplicate-namespace"}))

        :else
        (recur (rest xs) (conj seen (:namespace x)) (conj acc x)))
      acc)))

;; ---------------------------------------------------------------------------
;; Dependency analysis
;; ---------------------------------------------------------------------------

(defn- index-by-namespace [parsed]
  (into {} (map (fn [{:keys [namespace] :as f}] [namespace f])) parsed))

(defn- direct-violations [parsed sources to-prefix]
  (let [by-ns (index-by-namespace parsed)]
    (->> sources
         (mapcat
          (fn [source]
            (let [{:keys [file requires]} (get by-ns source)]
              (->> requires
                   (map :ns)
                   distinct
                   (filter #(starts-with? % to-prefix))
                   (map (fn [dep]
                          {:file file
                           :namespace source
                           :dependency dep
                           :via [source dep]}))))))
         (sort-by (juxt :namespace :dependency))
         vec)))

;; Breadth-first shortest paths. At each depth every node keeps exactly one
;; path: the lexicographically smallest of the shortest paths leading to it.
(defn- shortest-paths [graph start]
  (loop [seen #{start}
         best {start [start]}
         frontier [[start]]]
    (if (empty? frontier)
      best
      (let [candidates (->> frontier
                            (mapcat (fn [path]
                                      (map (fn [n] (conj path n))
                                           (get graph (peek path) []))))
                            (remove (fn [p] (contains? seen (peek p))))
                            distinct
                            (sort-by identity)
                            vec)
            chosen (reduce (fn [acc p]
                             (let [n (peek p)]
                               (if (contains? acc n) acc (assoc acc n p))))
                           {}
                           candidates)]
        (if (empty? chosen)
          best
          (recur (into seen (keys chosen))
                 (merge best chosen)
                 (vec (vals chosen))))))))

(defn- transitive-violations [parsed sources graph to-prefix]
  (let [by-ns (index-by-namespace parsed)]
    (->> sources
         (mapcat
          (fn [source]
            (let [file (:file (get by-ns source))
                  paths (shortest-paths graph source)]
              (->> paths
                   (filter (fn [[node _]]
                             (and (not= node source)
                                  (starts-with? node to-prefix))))
                   (map (fn [[node path]]
                          {:file file
                           :namespace source
                           :dependency node
                           :via (vec path)}))))))
         (sort-by (juxt :namespace :dependency))
         vec)))

(defn- violations [parsed {:keys [from-prefix to-prefix reachability]}]
  (let [from-prefix (str from-prefix)
        to-prefix (str to-prefix)
        parsed (filterv :namespace parsed)
        graph (into {}
                    (map (fn [{:keys [namespace requires]}]
                           [namespace (->> requires (map :ns) distinct vec)]))
                    parsed)
        sources (->> parsed
                     (map :namespace)
                     (filter #(starts-with? % from-prefix))
                     distinct
                     sort)]
    (if (= :transitive reachability)
      (transitive-violations parsed sources graph to-prefix)
      (direct-violations parsed sources to-prefix))))

(defn check [input]
  (let [parsed (->> (or (:files input) [])
                    (mapv parse-file)
                    mark-duplicates)
        errors (->> parsed
                    (filter :code)
                    (mapv #(select-keys % [:file :code]))
                    (sort-by (juxt :file :code))
                    vec)]
    (if (seq errors)
      {:violations [] :errors errors}
      {:violations (violations parsed (:rule input))})))
