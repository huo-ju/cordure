(ns plugin
  (:require [clojure.string :as str]))

(def ^:private eof-marker ::eof)

(defn- read-all-forms [content]
  (try
    (let [rdr (java.io.PushbackReader.
               (java.io.StringReader. (str content)))]
      (loop [acc []]
        (let [form (binding [*read-eval* false]
                     (read {:eof eof-marker} rdr))]
          (if (identical? form eof-marker)
            acc
            (recur (conj acc form))))))
    (catch Throwable _ ::read-error)))

(defn- ns-form? [form]
  (and (seq? form) (= 'ns (first form))))

(defn- parse-require-entry [entry]
  (cond
    (symbol? entry)
    entry

    (and (vector? entry) (pos? (count entry)) (symbol? (first entry)))
    (let [n (count entry)]
      (cond
        (= n 1) (first entry)
        (and (= n 3)
             (= :as (nth entry 1))
             (symbol? (nth entry 2))) (first entry)
        :else ::bad))

    :else ::bad))

(defn- parse-ns-form [form]
  (let [args (rest form)
        nm (first args)]
    (if-not (symbol? nm)
      ::bad
      (loop [clauses (rest args) deps #{}]
        (if (empty? clauses)
          {:namespace (str nm) :deps deps}
          (let [clause (first clauses)]
            (if-not (and (seq? clause) (= :require (first clause)))
              ::bad
              (let [parsed (map parse-require-entry (rest clause))]
                (if (some #(= ::bad %) parsed)
                  ::bad
                  (recur (rest clauses)
                         (into deps (map str parsed))))))))))))

(defn- analyze-file [{:keys [path content]}]
  (if-not (and (string? path) (str/ends-with? path ".clj"))
    {:path path :errors [{:code "unsupported-file" :file path}]}
    (let [forms (read-all-forms content)]
      (if (= ::read-error forms)
        {:path path :errors [{:code "unsupported-source" :file path}]}
        (let [ns-forms (filter ns-form? forms)]
          (cond
            (empty? ns-forms)
            {:path path :errors [{:code "missing-namespace" :file path}]}

            (> (count ns-forms) 1)
            {:path path :errors [{:code "unsupported-source" :file path}]}

            :else
            (let [parsed (parse-ns-form (first ns-forms))]
              (if (= ::bad parsed)
                {:path path :errors [{:code "unsupported-source" :file path}]}
                {:path path
                 :namespace (:namespace parsed)
                 :deps (:deps parsed)
                 :errors []}))))))))

(defn- analyze-all [files]
  (loop [remaining files seen #{} analyses [] errors []]
    (if (empty? remaining)
      {:analyses analyses :errors errors}
      (let [a (analyze-file (first remaining))
            errs (:errors a)
            nm (:namespace a)]
        (cond
          (seq errs)
          (recur (rest remaining) seen analyses (into errors errs))

          (contains? seen nm)
          (recur (rest remaining) seen analyses
                 (conj errors {:code "duplicate-namespace" :file (:path a)}))

          :else
          (recur (rest remaining) (conj seen nm) (conj analyses a) errors))))))

(defn- starts? [prefix s]
  (and (string? s) (string? prefix) (str/starts-with? s prefix)))

(defn- build-graph [analyses]
  (reduce (fn [g a]
            (assoc g (:namespace a) (vec (sort (distinct (:deps a))))))
          {}
          analyses))

(defn- shortest-paths [graph source]
  (loop [visited {source [source]}
         frontier [[source]]]
    (if (empty? frontier)
      visited
      (let [cands (reduce
                   (fn [m path]
                     (let [node (peek path)]
                       (reduce
                        (fn [m child]
                          (if (contains? visited child)
                            m
                            (let [p (conj path child)]
                              (if (and (contains? m child)
                                       (<= (compare (get m child) p) 0))
                                m
                                (assoc m child p)))))
                        m
                        (get graph node []))))
                   {}
                   frontier)]
        (if (empty? cands)
          visited
          (recur (merge visited cands) (vec (vals cands))))))))

(defn- sort-violations [viols]
  (vec (sort-by (juxt :namespace :dependency) viols)))

(defn- direct-violations [analyses graph from to]
  (->> analyses
       (filter #(starts? from (:namespace %)))
       (mapcat (fn [a]
                 (let [src (:namespace a)]
                   (for [dep (get graph src [])
                         :when (starts? to dep)]
                     {:file (:path a)
                      :namespace src
                      :dependency dep
                      :via [src dep]}))))
       (reduce (fn [m v] (assoc m [(:namespace v) (:dependency v)] v)) {})
       vals
       sort-violations))

(defn- transitive-violations [analyses graph from to]
  (->> analyses
       (filter #(starts? from (:namespace %)))
       (mapcat (fn [a]
                 (let [src (:namespace a)]
                   (for [[node path] (shortest-paths graph src)
                         :when (and (not= node src) (starts? to node))]
                     {:file (:path a)
                      :namespace src
                      :dependency node
                      :via path}))))
       (reduce (fn [m v] (assoc m [(:namespace v) (:dependency v)] v)) {})
       vals
       sort-violations))

(defn check [{:keys [files rule]}]
  (let [files (vec (sort-by :path (or files [])))
        {:keys [analyses errors]} (analyze-all files)
        errors (vec (sort-by (juxt :file :code) errors))]
    (if (seq errors)
      {:violations [] :errors errors}
      (let [graph (build-graph analyses)
            from (:from-prefix rule)
            to (:to-prefix rule)
            reach (:reachability rule)
            viols (cond
                    (= :transitive reach) (transitive-violations analyses graph from to)
                    (= :direct reach) (direct-violations analyses graph from to)
                    :else [])]
        {:violations viols}))))
