(ns plugin
  (:require [clojure.string :as str]))

(def ^:private eof-marker ::eof)

(defn- unsupported!
  []
  (throw (ex-info "unsupported-source" {:type :unsupported-source})))

(defn- read-forms
  "Read every top-level form with reader eval disabled. Never evaluates."
  [content]
  (let [rdr (java.io.PushbackReader. (java.io.StringReader. (str content)))
        opts {:eof eof-marker
              :read-cond :preserve
              :default (fn [_tag _form] (unsupported!))}]
    (loop [forms []]
      (let [f (read opts rdr)]
        (if (= eof-marker f)
          forms
          (recur (conj forms f)))))))

(defn- scan-form!
  "Reject reader conditionals and other unsupported reader constructs."
  [form]
  (cond
    (instance? clojure.lang.ReaderConditional form) (unsupported!)
    (seq? form) (do (doseq [x form] (scan-form! x)) nil)
    (vector? form) (do (doseq [x form] (scan-form! x)) nil)
    (set? form) (do (doseq [x form] (scan-form! x)) nil)
    (map? form) (do (doseq [e (seq form)]
                      (scan-form! (key e))
                      (scan-form! (val e)))
                    nil)
    :else nil))

(defn- ns-form?
  [form]
  (and (seq? form)
       (symbol? (first form))
       (= "ns" (name (first form)))))

(defn- require-spec
  "Supported shapes: namespace, [namespace], [namespace :as alias]."
  [spec]
  (cond
    (symbol? spec)
    [spec nil]

    (vector? spec)
    (cond
      (and (= 1 (count spec)) (symbol? (nth spec 0)))
      [(nth spec 0) nil]

      (and (= 3 (count spec))
           (symbol? (nth spec 0))
           (= :as (nth spec 1))
           (symbol? (nth spec 2)))
      [(nth spec 0) (nth spec 2)]

      :else (unsupported!))

    :else (unsupported!)))

(defn- parse-ns
  "Parse the single supported (ns symbol (:require ...)) shape."
  [form]
  (when-not (and (<= 2 (count form)) (symbol? (second form)))
    (unsupported!))
  (let [nm (str (second form))
        clauses (drop 2 form)]
    (loop [cs (seq clauses)
           requires []]
      (if (nil? cs)
        {:namespace nm :requires requires}
        (let [c (first cs)]
          (when-not (and (seq? c) (= :require (first c)))
            (unsupported!))
          (recur (next cs)
                 (into requires (map require-spec (rest c)))))))))

(defn- prefix?
  [s p]
  (str/starts-with? (str s) (str p)))

(defn- distances-to
  "Minimal number of require edges from each namespace to target, using
  reverse edges. Unreachable namespaces are absent. Terminates on cycles."
  [rev target]
  (loop [queue (conj clojure.lang.PersistentQueue/EMPTY target)
         dist {target 0}]
    (if (empty? queue)
      dist
      (let [n (peek queue)
            d (inc (get dist n))
            [q m] (reduce (fn [acc p]
                            (if (contains? (second acc) p)
                              acc
                              [(conj (first acc) p) (assoc (second acc) p d)]))
                          [(pop queue) dist]
                          (get rev n []))]
        (recur q m)))))

(defn- best-path
  "Shortest path a -> b, ties broken by the lexicographically smallest full
  namespace path. Nil when unreachable."
  [graph rev a b]
  (when-not (= a b)
    (let [dist (distances-to rev b)]
      (when (contains? dist a)
        (loop [path [a]]
          (let [cur (peek path)]
            (if (= cur b)
              path
              (let [d (get dist cur)
                    nexts (sort (filter (fn [n]
                                          (let [dn (get dist n)]
                                            (and dn (= d (inc dn)))))
                                        (get graph cur [])))]
                (when (seq nexts)
                  (recur (conj path (first nexts))))))))))))

(defn- dedupe-violations
  [viols]
  (->> (reduce (fn [acc v]
                 (let [k [(:namespace v) (:dependency v)]]
                   (if (contains? acc k) acc (assoc acc k v))))
               {}
               viols)
       vals
       (sort-by (juxt :namespace :dependency))
       vec))

(defn- process-file
  [path content seen]
  (if-not (str/ends-with? (str path) ".clj")
    {:file path :error "unsupported-file"}
    (try
      (let [forms (read-forms content)]
        (doseq [f forms] (scan-form! f))
        (let [ns-forms (filter ns-form? forms)]
          (cond
            (> (count ns-forms) 1) {:file path :error "unsupported-source"}
            (empty? ns-forms) {:file path :error "missing-namespace"}
            :else
            (let [info (parse-ns (first ns-forms))]
              (if (contains? seen (:namespace info))
                {:file path :error "duplicate-namespace"}
                {:file path :ok (assoc info :file path)})))))
      (catch Throwable _ {:file path :error "unsupported-source"}))))

(defn check
  [{:keys [files rule]}]
  (let [from-prefix (str (:from-prefix rule))
        to-prefix (str (:to-prefix rule))
        raw-reach (:reachability rule)
        reach (if (keyword? raw-reach) raw-reach (keyword (str raw-reach)))
        processed (loop [remaining (seq files)
                         seen #{}
                         acc []]
                    (if (nil? remaining)
                      acc
                      (let [{:keys [path content]} (first remaining)
                            path-str (str path)
                            result (process-file path-str content seen)]
                        (recur (next remaining)
                               (if (:ok result)
                                 (conj seen (get-in result [:ok :namespace]))
                                 seen)
                               (conj acc result)))))
        errors (->> processed
                    (filter :error)
                    (map (fn [r] {:file (:file r) :code (:error r)}))
                    (sort-by (juxt :file :code))
                    vec)]
    (if (seq errors)
      {:violations [] :errors errors}
      (let [infos (map :ok processed)
            file-of (into {} (map (juxt :namespace :file) infos))
            graph (into {}
                        (map (fn [i]
                               [(:namespace i)
                                (vec (sort (distinct (map (comp str first) (:requires i)))))])
                             infos))
            rev (reduce (fn [acc [src targets]]
                          (reduce (fn [a t] (update a t (fnil conj []) src)) acc targets))
                        {}
                        graph)
            rev (into {} (map (fn [[k v]] [k (vec (sort (distinct v)))]) rev))
            nodes (into (set (keys graph)) (mapcat val graph))
            viols (if (= :transitive reach)
                    (for [src (map :namespace infos)
                          :when (prefix? src from-prefix)
                          dst (sort (filter #(and (prefix? % to-prefix) (not= % src)) nodes))
                          :let [p (best-path graph rev src dst)]
                          :when (seq p)]
                      {:file (get file-of src)
                       :namespace src
                       :dependency dst
                       :via (vec p)})
                    (for [{:keys [namespace requires file]} infos
                          :when (prefix? namespace from-prefix)
                          [target _alias] requires
                          :let [t (str target)]
                          :when (prefix? t to-prefix)]
                      {:file file
                       :namespace namespace
                       :dependency t
                       :via [namespace t]}))]
        {:violations (dedupe-violations viols)}))))
