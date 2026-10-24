(ns plugin
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private eof-sentinel (Object.))

(defn- rejecting-reader [tag]
  (fn [_]
    (throw (ex-info (str "rejected tagged literal: " tag) {:tag tag}))))

(defn- read-single
  "Reads exactly one EDN value from content. Returns ::invalid when the input is
  empty, has trailing forms, or cannot be read as plain EDN."
  [content]
  (let [opts {:eof eof-sentinel
              :readers {'inst (rejecting-reader "inst")
                        'uuid (rejecting-reader "uuid")}
              :default (fn [tag _]
                         (throw (ex-info (str "rejected tagged literal: " tag) {:tag tag})))}
        rdr (java.io.PushbackReader. (java.io.StringReader. content))
        first-value (edn/read opts rdr)]
    (if (identical? first-value eof-sentinel)
      ::invalid
      (let [second-value (edn/read opts rdr)]
        (if (identical? second-value eof-sentinel)
          first-value
          ::invalid)))))

(defn- edn-file? [path]
  (str/ends-with? (str path) ".edn"))

(defn- parse-file
  "Returns {:value v} on success or {:error {:file .. :code ..}}."
  [f]
  (let [path (:path f)
        content (:content f)]
    (if-not (edn-file? path)
      {:error {:file path :code "unsupported-file"}}
      (try
        (let [v (read-single (str content))]
          (cond
            (= ::invalid v) {:error {:file path :code "invalid-edn"}}
            (map? v) {:value v}
            :else {:error {:file path :code "not-map"}}))
        (catch Throwable _ {:error {:file path :code "invalid-edn"}})))))

(defn- ->keyword-path [path]
  (mapv keyword path))

(defn- lookup
  "Traverses maps only. Returns {:present true :value v} or {:missing true}."
  [m kpath]
  (loop [cur m ks kpath]
    (if-not (seq ks)
      {:present true :value cur}
      (if-not (map? cur)
        {:missing true}
        (let [k (first ks)]
          (if (contains? cur k)
            (recur (get cur k) (rest ks))
            {:missing true}))))))

(defn- type-ok? [t v]
  (case (str t)
    "any" true
    "string" (string? v)
    "integer" (integer? v)
    "number" (number? v)
    "boolean" (boolean? v)
    "map" (map? v)
    "vector" (vector? v)
    "list" (list? v)
    "set" (set? v)
    "keyword" (keyword? v)
    "symbol" (symbol? v)
    "nil" (nil? v)
    true))

(defn- file-issues [path value rules]
  (mapcat
   (fn [rule]
     (let [raw-path (vec (:path rule))
           res (lookup value (->keyword-path raw-path))]
       (cond
         (:missing res) [{:file path :path raw-path :code "missing-key"}]
         (type-ok? (:type rule) (:value res)) []
         :else [{:file path :path raw-path :code "type-mismatch"}])))
   rules))

(defn- compare-lex-path
  "True element-wise (lexicographic) order for rule path vectors; a prefix
  sorts before its extensions."
  [a b]
  (loop [i 0]
    (let [ca (count a)
          cb (count b)]
      (cond
        (and (= i ca) (= i cb)) 0
        (= i ca) -1
        (= i cb) 1
        :else
        (let [c (compare (nth a i) (nth b i))]
          (if (zero? c) (recur (inc i)) c))))))

(defn- compare-issue [x y]
  (let [c (compare (:file x) (:file y))]
    (if-not (zero? c)
      c
      (let [c2 (compare-lex-path (:path x) (:path y))]
        (if-not (zero? c2) c2 (compare (:code x) (:code y)))))))

(defn check [{:keys [files rules]}]
  (let [files (vec files)
        rules (vec rules)
        parsed (mapv (fn [f] [f (parse-file f)]) files)
        errors (->> parsed
                    (keep (fn [[_ r]] (:error r)))
                    (sort-by (juxt :file :code))
                    vec)]
    (if (seq errors)
      {:issues [] :errors errors}
      (let [issues (->> parsed
                        (mapcat (fn [[f r]] (file-issues (:path f) (:value r) rules)))
                        (sort compare-issue)
                        vec)
            deduped (reduce (fn [acc i]
                              (if (= i (peek acc)) acc (conj acc i)))
                            []
                            issues)]
        {:issues deduped}))))
