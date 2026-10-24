(ns plugin
  (:require [clojure.string :as string]))

;; ----------------------------- reading -----------------------------

(defn- read-forms
  "Read every top-level form in CONTENT with reader-eval disabled.
  Returns a vector of forms; throws on any unsupported reader form."
  [content]
  (binding [*read-eval* false]
    (let [rdr (java.io.PushbackReader. (java.io.StringReader. content))]
      (loop [acc []]
        (let [form (read {:eof ::eof} rdr)]
          (if (identical? ::eof form)
            acc
            (recur (conj acc form))))))))

;; --------------------------- ns parsing ----------------------------

(defn- ns-head? [form]
  (and (seq? form)
       (symbol? (first form))
       (= "ns" (name (first form)))))

(defn- parse-spec
  "Parse one :require spec. Supported: sym | [sym] | [sym :as alias]."
  [spec]
  (cond
    (symbol? spec)
    {:ok true :target spec}

    (vector? spec)
    (let [v (vec spec)
          n (count v)]
      (cond
        (and (= n 1) (symbol? (nth v 0)))
        {:ok true :target (nth v 0)}

        (and (= n 3)
             (symbol? (nth v 0))
             (= :as (nth v 1))
             (symbol? (nth v 2)))
        {:ok true :target (nth v 0)}

        :else
        {:ok false}))

    :else
    {:ok false}))

(defn- parse-require-clause [clause]
  (loop [specs (rest clause) acc []]
    (if (empty? specs)
      {:ok true :targets acc}
      (let [r (parse-spec (first specs))]
        (if (:ok r)
          (recur (rest specs) (conj acc (:target r)))
          {:ok false})))))

(defn- parse-ns-form
  "Returns {:ok true :namespace sym :targets [sym ...]} or {:ok false}."
  [form]
  (let [parts (rest form)]
    (if (and (seq parts) (symbol? (first parts)))
      (let [nsp (first parts)]
        (loop [clauses (rest parts) acc []]
          (if (empty? clauses)
            {:ok true :namespace nsp :targets acc}
            (let [c (first clauses)]
              (if (and (seq? c) (seq c) (= :require (first c)))
                (let [r (parse-require-clause c)]
                  (if (:ok r)
                    (recur (rest clauses) (into acc (:targets r)))
                    {:ok false}))
                {:ok false})))))
      {:ok false})))

;; --------------------------- file analysis -------------------------

(defn- clj-path? [path]
  (and (string? path) (string/ends-with? path ".clj")))

(defn- analyze
  "Process files in path order. Returns {:errors [...] :records [...]}."
  [files]
  (loop [fs files
         seen #{}
         errors []
         records []]
    (if-let [f (first fs)]
      (let [path (:path f)
            content (or (:content f) "")]
        (if-not (clj-path? path)
          (recur (rest fs)
                 seen
                 (conj errors {:file path :code "unsupported-file"})
                 records)
          (let [forms (try
                        (read-forms content)
                        (catch Throwable _ ::read-error))]
            (if (= ::read-error forms)
              (recur (rest fs)
                     seen
                     (conj errors {:file path :code "unsupported-source"})
                     records)
              (let [ns-forms (filter ns-head? forms)]
                (cond
                  (empty? ns-forms)
                  (recur (rest fs)
                         seen
                         (conj errors {:file path :code "missing-namespace"})
                         records)

                  (> (count ns-forms) 1)
                  (recur (rest fs)
                         seen
                         (conj errors {:file path :code "unsupported-source"})
                         records)

                  :else
                  (let [parsed (parse-ns-form (first ns-forms))]
                    (if-not (:ok parsed)
                      (recur (rest fs)
                             seen
                             (conj errors {:file path :code "unsupported-source"})
                             records)
                      (let [nsname (str (:namespace parsed))]
                        (if (contains? seen nsname)
                          (recur (rest fs)
                                 seen
                                 (conj errors {:file path :code "duplicate-namespace"})
                                 records)
                          (recur (rest fs)
                                 (conj seen nsname)
                                 errors
                                 (conj records {:path path
                                                :namespace nsname
                                                :targets (mapv str (:targets parsed))}))))))))))))
      {:errors errors :records records})))

;; ------------------------- graph utilities -------------------------

(defn- build-edges
  "Map of namespace string -> vector of distinct target namespace strings."
  [records]
  (reduce (fn [m {:keys [namespace targets]}]
            (update m namespace
                    (fn [cur] (vec (distinct (concat (or cur []) targets))))))
          {}
          records))

(defn- shortest-paths
  "Layered BFS from START over EDGES. Returns a map of reachable namespace ->
  path vector (starting at START). Shortest length wins; among equal-length
  paths the lexicographically smallest full namespace path wins. Unknown
  targets have no outgoing edges; cycles terminate because each namespace is
  finalized once."
  [edges start]
  (loop [level {start [start]}
         visited #{start}
         out {}]
    (if (empty? level)
      out
      (let [cands (for [[node path] level
                        t (get edges node [])
                        :when (not (contains? visited t))]
                    [t (conj path t)])
            best (reduce (fn [m [t p]]
                           (if-let [cur (get m t)]
                             (if (neg? (compare p cur)) (assoc m t p) m)
                             (assoc m t p)))
                         {}
                         cands)]
        (recur best
               (into visited (keys best))
               (merge out best))))))

;; --------------------------- violations ----------------------------

(defn- dedup-sorted [violations]
  (->> (sort-by (juxt :namespace :dependency) violations)
       (reduce (fn [{:keys [seen out]} v]
                 (let [k [(:namespace v) (:dependency v)]]
                   (if (contains? seen k)
                     {:seen seen :out out}
                     {:seen (conj seen k) :out (conj out v)})))
               {:seen #{} :out []})
       :out
       vec))

(defn- build-direct [records from-prefix to-prefix]
  (->> (for [{:keys [path namespace targets]} records
             t targets
             :when (and (string/starts-with? namespace from-prefix)
                        (string/starts-with? t to-prefix))]
         {:file path
          :namespace namespace
          :dependency t
          :via [namespace t]})
       dedup-sorted))

(defn- build-transitive [records from-prefix to-prefix]
  (let [edges (build-edges records)]
    (->> (for [{:keys [path namespace]} records
               :when (string/starts-with? namespace from-prefix)
               :let [paths (shortest-paths edges namespace)]
               [node via] paths
               :when (and (not= node namespace)
                          (string/starts-with? node to-prefix))]
           {:file path
            :namespace namespace
            :dependency node
            :via via})
         dedup-sorted)))

;; ------------------------------ entry ------------------------------

(defn check [{:keys [files rule]}]
  (let [{:keys [errors records]} (analyze (or files []))
        from-prefix (or (:from-prefix rule) "")
        to-prefix (or (:to-prefix rule) "")]
    (if (seq errors)
      {:violations []
       :errors (vec (sort-by (juxt :file :code) errors))}
      {:violations (if (= :transitive (:reachability rule))
                     (build-transitive records from-prefix to-prefix)
                     (build-direct records from-prefix to-prefix))})))
