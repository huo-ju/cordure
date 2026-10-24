(ns plugin
  (:require [clojure.string :as str]
            [clojure.set :as set]))

(defn- unsupported-file? [path]
  (not (str/ends-with? path ".clj")))

(def ^:private supported-clauses #{:require})

(defn- parse-ns-decl
  "Reads content and returns {:namespace sym :requires [sym ...]} or
  {:error code}. Supports exactly one top-level (ns sym clauses...) where
  clauses are (:require sym) or (:require [sym] [sym :as alias])."
  [content]
  (let [rdr (try
              (clojure.lang.LineNumberingPushbackReader.
               (java.io.StringReader. content))
              (catch Throwable _ nil))
        eof (Object.)
        read-form (fn []
                    (try
                      (read {:eof eof :read-cond :allow :features #{}} rdr)
                      (catch Throwable _ ::read-error)))
        forms (loop [acc []]
                (let [f (read-form)]
                  (cond
                    (= f eof) acc
                    (= f ::read-error) (conj acc ::read-error)
                    :else (recur (conj acc f)))))
        read-failed? (some #(= ::read-error %) forms)]
    (cond
      read-failed? {:error "unsupported-source"}
      :else
      (let [top-level (remove nil? forms)
            ;; Reader conditionals / tagged literals appear as reader objects;
            ;; ignore them here since hosts supply plain .clj.
            top-level (vec top-level)
            ns-forms (filter #(and (seq? %) (= 'ns (first %))) top-level)]
        (cond
          (empty? ns-forms) {:error "missing-namespace"}
          (> (count ns-forms) 1) {:error "unsupported-source"}
          :else
          (let [nf (first ns-forms)
                args (rest nf)]
            (if (or (empty? args) (not (symbol? (first args))))
              {:error "unsupported-source"}
              (let [nm (first args)
                    clauses (rest args)]
                (loop [cs (seq clauses) requires [] ok? true]
                  (cond
                    (not ok?) {:error "unsupported-source"}
                    (nil? cs) {:namespace nm :requires requires}
                    :else
                    (let [c (first cs)]
                      (cond
                        ;; must be a list clause starting with a keyword
                        (not (seq? c)) {:error "unsupported-source"}
                        (not (keyword? (first c))) {:error "unsupported-source"}
                        (not (contains? supported-clauses (first c)))
                        {:error "unsupported-source"}
                        :else
                        (let [specs (rest c)]
                          (loop [ss (seq specs) reqs requires bad? false]
                            (cond
                              bad? {:error "unsupported-source"}
                              (nil? ss) (recur (next cs) reqs true)
                              (symbol? (first ss))
                              (recur (next ss) (conj reqs (first ss)) false)
                              (and (vector? (first ss))
                                   (<= 1 (count (first ss)) 3)
                                   (symbol? (nth (first ss) 0))
                                   (or (= 1 (count (first ss)))
                                       (and (= 3 (count (first ss)))
                                            (= :as (nth (first ss) 1))
                                            (symbol? (nth (first ss) 2)))))
                              (recur (next ss) (conj reqs (nth (first ss) 0)) false)
                              :else {:error "unsupported-source"}))))))))))))))

(defn- starts-with? [s prefix]
  (and (string? s) (string? prefix) (str/starts-with? s prefix)))

(defn- ns-name->str [sym] (str sym))

(defn- process-file [path content]
  (if (unsupported-file? path)
    {:error {:file path :code "unsupported-file"}}
    (let [r (parse-ns-decl content)]
      (if (:error r)
        {:error {:file path :code (:error r)}}
        {:ok {:file path
              :namespace (ns-name->str (:namespace r))
              :requires (mapv ns-name->str (:requires r))}}))))

(defn- reachable-direct [graph from to-prefix?]
  (->> (get graph from [])
       (filter to-prefix?)
       distinct
       vec))

(defn- build-graph [entries]
  (reduce (fn [g {:keys [namespace requires]}]
            (update g namespace (fnil into []) requires))
          {}
          entries))

(defn- shortest-path
  "BFS from start to any node matching pred. Returns vector of ns strings
  (including endpoints) or nil. Chooses shortest, then lexicographically
  smallest full path on ties."
  [graph start pred]
  (if (pred start)
    [start]
    (loop [frontier [[start]]
           visited #{start}
           found []]
      (if (empty? frontier)
        (first (sort found))
        (let [next-frontier
              (reduce
               (fn [acc path]
                 (let [node (peek path)]
                   (reduce
                    (fn [a nbr]
                      (if (contains? visited nbr)
                        a
                        (let [np (conj path nbr)]
                          (conj a np))))
                    acc
                    (get graph node []))))
               []
               frontier)]
          (let [next-frontier (vec next-frontier)
                visited' (into visited (map peek next-frontier))
                hits (filter #(pred (peek %)) next-frontier)]
            (if (seq hits)
              (first (sort hits))
              (recur next-frontier visited' found))))))))

(defn check [{:keys [files rule]}]
  (let [from-prefix (:from-prefix rule)
        to-prefix (:to-prefix rule)
        reachability (:reachability rule)
        from? (fn [ns] (starts-with? ns from-prefix))
        to? (fn [ns] (starts-with? ns to-prefix))
        processed (mapv (fn [{:keys [path content]}]
                          (process-file path content))
                        files)
        errors (->> processed (keep :error) (sort-by (juxt :file :code)) vec)]
    (if (seq errors)
      {:violations [] :errors errors}
      (let [oks (keep :ok processed)
            ;; detect duplicates in path order
            dups (loop [seen #{} remaining oks acc []]
                   (if (empty? remaining)
                     acc
                     (let [e (first remaining)]
                       (if (contains? seen (:namespace e))
                         (recur seen (next remaining)
                                (conj acc {:file (:file e) :code "duplicate-namespace"}))
                         (recur (conj seen (:namespace e)) (next remaining) acc)))))
            errors2 (->> dups (sort-by (juxt :file :code)) vec)]
        (if (seq errors2)
          {:violations [] :errors errors2}
          (let [graph (build-graph oks)
                file-of (into {} (map (juxt :namespace :file) oks))
                direct? (= "direct" (name reachability))]
            (->> oks
                 (filter #(from? (:namespace %)))
                 (mapcat
                  (fn [{:keys [namespace file]}]
                    (if direct?
                      (->> (reachable-direct graph namespace to?)
                           (map (fn [dep] {:file file
                                           :namespace namespace
                                           :dependency dep
                                           :via [namespace dep]})))
                      (let [targets (->> (keys graph)
                                         (filter to?)
                                         (filter #(not= % namespace)))]
                        (for [t targets
                              :let [path (shortest-path graph namespace #(= % t))]
                              :when (and path (>= (count path) 2))]
                          {:file file
                           :namespace namespace
                           :dependency t
                           :via path})))))
                 (reduce (fn [acc v]
                           (if (some #(and (= (:namespace %) (:namespace v))
                                           (= (:dependency %) (:dependency v)))
                                     acc)
                             acc
                             (conj acc v)))
                         [])
                 (sort-by (juxt :namespace :dependency))
                 vec
                 (hash-map :violations))))))))
