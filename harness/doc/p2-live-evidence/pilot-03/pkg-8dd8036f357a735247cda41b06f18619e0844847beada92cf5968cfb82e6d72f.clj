(ns plugin
  (:require [clojure.string :as str]
            [clojure.edn :as edn]))

;;; ---------------------------------------------------------------------------
;;; Reading: data-only reader, no eval, no tagged literals
;;; ---------------------------------------------------------------------------

(defn- unsupported! [msg]
  (throw (ex-info msg {:reason :unsupported-source})))

(defn- read-forms [content]
  (let [rdr (java.io.PushbackReader. (java.io.StringReader. (str content)))
        eof (Object.)]
    (loop [acc []]
      (let [form (edn/read {:eof eof
                            :default (fn [tag _]
                                       (unsupported! (str "tagged literal " tag)))}
                           rdr)]
        (if (identical? form eof)
          acc
          (recur (conj acc form)))))))

;;; ---------------------------------------------------------------------------
;;; ns form parsing
;;; ---------------------------------------------------------------------------

(defn- require-spec-names [spec]
  (cond
    (symbol? spec)
    [spec]

    (vector? spec)
    (if (and (contains? #{1 3} (count spec))
             (symbol? (first spec))
             (or (= 1 (count spec))
                 (and (= :as (second spec)) (symbol? (nth spec 2)))))
      [(first spec)]
      (unsupported! "unsupported require spec"))

    :else
    (unsupported! "unsupported require spec")))

(defn- parse-ns [form]
  (when-not (seq? form) (unsupported! "not a list"))
  (when-not (= 'ns (first form)) (unsupported! "not an ns form"))
  (when (< (count form) 2) (unsupported! "ns without name"))
  (let [nm (second form)]
    (when-not (symbol? nm) (unsupported! "ns name must be a symbol"))
    (let [clauses (drop 2 form)
          requires (mapcat
                     (fn [clause]
                       (when-not (and (seq? clause) (keyword? (first clause)))
                         (unsupported! "unsupported ns clause"))
                       (when-not (= :require (first clause))
                         (unsupported! "unsupported ns clause"))
                       (mapcat require-spec-names (rest clause)))
                     clauses)]
      {:namespace (str nm)
       :requires (vec requires)})))

(defn- parse-file [path content]
  (if-not (str/ends-with? (str path) ".clj")
    {:err "unsupported-file"}
    (try
      (let [forms (read-forms content)
            ns-forms (filter #(and (seq? %) (= 'ns (first %))) forms)]
        (cond
          (empty? ns-forms) {:err "missing-namespace"}
          (> (count ns-forms) 1) {:err "unsupported-source"}
          :else {:ok (parse-ns (first ns-forms))}))
      (catch Throwable _ {:err "unsupported-source"}))))

;;; ---------------------------------------------------------------------------
;;; Graph collection
;;; ---------------------------------------------------------------------------

(defn- analyze [files]
  (reduce
    (fn [acc {:keys [path content]}]
      (let [path (str path)
            parsed (parse-file path content)]
        (if-let [code (:err parsed)]
          (update acc :errors conj {:file path :code code})
          (let [nm (get-in parsed [:ok :namespace])]
            (if (contains? (:seen acc) nm)
              (update acc :errors conj {:file path :code "duplicate-namespace"})
              (-> acc
                  (assoc-in [:seen nm] path)
                  (assoc-in [:nodes nm] {:file path
                                         :requires (set (get-in parsed [:ok :requires]))})))))))
    {:errors [] :nodes {} :seen {}}
    (sort-by :path (or files []))))

(defn- sorted-errors [errors]
  (vec (sort-by (juxt :file :code) errors)))

;;; ---------------------------------------------------------------------------
;;; Reachability
;;; ---------------------------------------------------------------------------

;; The host may deliver reachability as the keyword :transitive or as the
;; string "transitive"; everything that is not explicitly direct is treated as
;; transitive so the advertised capability is never silently downgraded.
(defn- transitive-rule? [reachability]
  (not (contains? #{:direct "direct"} reachability)))

(defn- direct-paths [node src]
  (into {} (map (fn [d] [d [src d]]) (:requires node))))

(defn- requires-of [nodes node]
  (get-in nodes [node :requires] #{}))

;; Cycle-safe breadth-first search. Each layer holds the best (shortest, then
;; lexicographically smallest) known path per node; nodes already settled are
;; never revisited, so cycles terminate and the shortest path always wins.
;; Namespaces with no supplied file have no outgoing edges (terminal nodes).
(defn- reach [nodes src]
  (loop [frontier {src [src]}
         found {}]
    (if (empty? frontier)
      found
      (let [cands (reduce-kv
                    (fn [m node path]
                      (reduce (fn [m d]
                                (if (or (= d src) (contains? found d))
                                  m
                                  (update m d (fnil conj []) (conj path d))))
                              m
                              (requires-of nodes node)))
                    {}
                    frontier)
            step (reduce-kv (fn [m n ps]
                              (assoc m n (first (sort ps))))
                            {} cands)]
        (recur step (merge found step))))))

;;; ---------------------------------------------------------------------------
;;; Violations
;;; ---------------------------------------------------------------------------

(defn- violations-for [nodes {:keys [from-prefix to-prefix reachability]}]
  (let [from-prefix (str from-prefix)
        to-prefix (str to-prefix)
        transitive? (transitive-rule? reachability)]
    (->> (for [[nm node] nodes
               :when (str/starts-with? nm from-prefix)]
           (let [deps (if transitive?
                        (reach nodes nm)
                        (direct-paths node nm))]
             (for [[dep path] deps
                   :when (str/starts-with? dep to-prefix)]
               {:file (:file node)
                :namespace nm
                :dependency dep
                :via (vec path)})))
         (apply concat)
         (reduce (fn [m v] (assoc m [(:namespace v) (:dependency v)] v)) {})
         vals
         (sort-by (juxt :namespace :dependency))
         vec)))

(defn check [{:keys [files rule]}]
  (let [{:keys [errors nodes]} (analyze files)]
    (if (seq errors)
      {:violations [] :errors (sorted-errors errors)}
      {:violations (violations-for nodes (or rule {}))})))
