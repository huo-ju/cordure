(ns plugin
  (:require [clojure.string :as str]))

(defn- clj-file? [path]
  (and (string? path) (str/ends-with? path ".clj")))

(defn- read-forms
  "Reads all top-level forms from content with reader eval disabled.
  Returns {:forms [...]} or {:error :read}."
  [content]
  (let [rdr (clojure.lang.LineNumberingPushbackReader.
             (java.io.StringReader. (str content)))
        eof (Object.)]
    (try
      (loop [acc []]
        (let [f (read {:eof eof :read-cond :allow :features #{}} rdr)]
          (if (identical? f eof)
            {:forms acc}
            (recur (conj acc f)))))
      (catch Throwable _
        {:error :read}))))

(defn- require-spec->ns
  "Given a single :require spec, returns namespace symbol or ::invalid."
  [spec]
  (cond
    (symbol? spec) spec
    (and (vector? spec)
         (<= 1 (count spec) 3)
         (symbol? (first spec))
         (or (= 1 (count spec))
             (and (= 3 (count spec))
                  (= :as (second spec))
                  (symbol? (nth spec 2)))))
    (first spec)
    :else ::invalid))

(defn- parse-require-clause
  "Parses specs of a (:require ...) clause into a vector of ns symbols,
  or ::invalid."
  [specs]
  (reduce (fn [acc s]
            (if (= ::invalid acc)
              (reduced ::invalid)
              (let [n (require-spec->ns s)]
                (if (= ::invalid n)
                  (reduced ::invalid)
                  (conj acc n)))))
          []
          specs))

(defn- parse-ns-form
  "Returns {:namespace sym :requires [sym...]} or ::invalid."
  [form]
  (if-not (and (seq? form) (= 'ns (first form)))
    ::invalid
    (let [args (rest form)]
      (if (or (empty? args) (not (symbol? (first args))))
        ::invalid
        (let [nm (first args)
              clauses (rest args)]
          (loop [cs (seq clauses) requires []]
            (cond
              (nil? cs) {:namespace nm :requires requires}
              :else
              (let [c (first cs)]
                (if-not (and (seq? c)
                             (keyword? (first c))
                             (= :require (first c)))
                  ::invalid
                  (let [parsed (parse-require-clause (rest c))]
                    (if (= ::invalid parsed)
                      ::invalid
                      (recur (next cs) (into requires parsed)))))))))))))

(defn- parse-file
  "Returns {:ok {:file :namespace :requires}} or {:error {:file :code}}."
  [path content]
  (if-not (clj-file? path)
    {:error {:file path :code "unsupported-file"}}
    (let [r (read-forms content)]
      (if (:error r)
        {:error {:file path :code "unsupported-source"}}
        (let [ns-forms (filter #(and (seq? %) (= 'ns (first %))) (:forms r))]
          (cond
            (empty? ns-forms)
            {:error {:file path :code "missing-namespace"}}

            (> (count ns-forms) 1)
            {:error {:file path :code "unsupported-source"}}

            :else
            (let [p (parse-ns-form (first ns-forms))]
              (if (= ::invalid p)
                {:error {:file path :code "unsupported-source"}}
                {:ok {:file path
                      :namespace (str (:namespace p))
                      :requires (mapv str (:requires p))}}))))))))

(defn- prefix? [s prefix]
  (and (string? s) (string? prefix) (str/starts-with? s prefix)))

(defn- duplicate-errors [oks]
  (loop [remaining oks seen #{} acc []]
    (if (empty? remaining)
      acc
      (let [e (first remaining)]
        (if (contains? seen (:namespace e))
          (recur (next remaining) seen
                 (conj acc {:file (:file e) :code "duplicate-namespace"}))
          (recur (next remaining) (conj seen (:namespace e)) acc))))))

(defn- build-graph [oks]
  (reduce (fn [g {:keys [namespace requires]}]
            (update g namespace (fnil into []) requires))
          {}
          oks))

(defn- lex-key [path] (vec path))

(defn- bfs-shortest
  "Returns shortest path (vector of namespaces) from start to node target,
  or nil. Ties broken by lexicographically smallest full path."
  [graph start target]
  (when (and (= start target) (contains? graph start))
    [start])
  (loop [frontier [[start]] visited #{start}]
    (if (empty? frontier)
      nil
      (let [cands (for [path frontier
                        nbr (get graph (peek path) [])
                        :when (not (contains? visited nbr))]
                    (conj path nbr))
            hits (filter #(= (peek %) target) cands)]
        (if (seq hits)
          (first (sort-by lex-key hits))
          (let [nf (vec cands)]
            (recur nf (into visited (map peek nf)))))))))

(defn- direct-violations [oks graph to?]
  (->> oks
       (mapcat
        (fn [{:keys [namespace file]}]
          (when (prefix? namespace namespace) ; placeholder, replaced below
            nil)))
       vec))

(defn- make-violations [oks graph from? to? reachability]
  (let [direct? (= "direct" (str reachability))
        targets (->> (keys graph) (filter to?) sort vec)]
    (->> oks
         (filter #(from? (:namespace %)))
         (mapcat
          (fn [{:keys [namespace file]}]
            (if direct?
              (for [dep (distinct (get graph namespace []))
                    :when (to? dep)]
                {:file file :namespace namespace :dependency dep
                 :via [namespace dep]})
              (for [t targets
                    :when (not= t namespace)
                    :let [p (bfs-shortest graph namespace t)]
                    :when (and p (>= (count p) 2))]
                {:file file :namespace namespace :dependency t :via p}))))
         (reduce (fn [acc v]
                   (if (some #(and (= (:namespace %) (:namespace v))
                                   (= (:dependency %) (:dependency v)))
                             acc)
                     acc
                     (conj acc v)))
                 [])
         (sort-by (juxt :namespace :dependency))
         vec)))

(defn check [{:keys [files rule]}]
  (let [files (or files [])
        rule (or rule {})
        from-prefix (:from-prefix rule)
        to-prefix (:to-prefix rule)
        reachability (:reachability rule)
        from? #(prefix? % from-prefix)
        to? #(prefix? % to-prefix)
        processed (mapv (fn [f] (parse-file (:path f) (:content f))) files)
        parse-errors (->> processed (keep :error) vec)]
    (if (seq parse-errors)
      {:violations []
       :errors (vec (sort-by (juxt :file :code) parse-errors))}
      (let [oks (vec (keep :ok processed))
            dups (duplicate-errors oks)]
        (if (seq dups)
          {:violations []
           :errors (vec (sort-by (juxt :file :code) dups))}
          (let [graph (build-graph oks)]
            {:violations (make-violations oks graph from? to? reachability)}))))))
