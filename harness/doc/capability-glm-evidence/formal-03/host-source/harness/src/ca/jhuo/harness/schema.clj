(ns ca.jhuo.harness.schema
  "The deliberately small JSON Schema vocabulary used at P2 data boundaries."
  (:require [clojure.set :as set]
            [clojure.data.json :as json])
  (:import [java.io PushbackReader StringReader]))

(defn read-json
  "One complete JSON value, with a depth bound before entering the parser."
  [text]
  (loop [characters (seq text) depth 0 quoted? false escaped? false]
    (when-let [c (first characters)]
      (when (> depth 100)
        (throw (ex-info "JSON nesting exceeds limit" {:error/type :schema/json-depth})))
      (cond
        escaped? (recur (next characters) depth quoted? false)
        (and quoted? (= c \\)) (recur (next characters) depth true true)
        (= c \") (recur (next characters) depth (not quoted?) false)
        quoted? (recur (next characters) depth true false)
        (#{\{ \[} c) (recur (next characters) (inc depth) false false)
        (#{\} \]} c) (recur (next characters) (dec depth) false false)
        :else (recur (next characters) depth false false))))
  (with-open [reader (PushbackReader. (StringReader. text) 64)]
    (let [value (json/read reader :key-fn keyword)
          eof (Object.)]
      (when-not (identical? eof (json/read reader :eof-error? false :eof-value eof))
        (throw (ex-info "Trailing JSON data" {:error/type :schema/json-trailing})))
      value)))

(defn json-value
  "Convert Clojure data to JSON-shaped data, rejecting opaque values."
  [x]
  (cond
    (or (nil? x) (string? x) (boolean? x)) x
    (keyword? x) (if-let [n (namespace x)] (str n "/" (name x)) (name x))
    (number? x) (if (Double/isFinite (double x)) x
                   (throw (ex-info "Non-finite JSON number" {:error/type :schema/json})))
    (map? x) (let [pairs (mapv (fn [[k v]]
                                (when-not (or (keyword? k) (string? k))
                                  (throw (ex-info "Invalid JSON object key"
                                                  {:error/type :schema/json})))
                                [(json-value k) (json-value v)]) x)]
               (when-not (= (count pairs) (count (distinct (map first pairs))))
                 (throw (ex-info "Ambiguous JSON object keys" {:error/type :schema/json})))
               (into {} pairs))
    (sequential? x) (mapv json-value x)
    :else (throw (ex-info "Value is not JSON data" {:error/type :schema/json}))))

(def ^:private vocabulary
  #{"type" "description" "title" "properties" "required" "additionalProperties"
    "items" "enum" "minimum" "maximum" "minItems" "maxItems" "minLength" "maxLength"})
(def ^:private types #{"object" "array" "string" "integer" "number" "boolean" "null"})

(defn assert-schema!
  "Reject unsupported constraints rather than silently pretending to enforce them."
  [schema]
  (let [s (json-value schema)]
    (when-not (and (map? s) (types (get s "type"))
                   (empty? (set/difference (set (keys s)) vocabulary)))
      (throw (ex-info "Unsupported schema" {:error/type :schema/unsupported})))
    (doseq [k ["description" "title"] :when (contains? s k)]
      (when-not (string? (get s k))
        (throw (ex-info "Schema annotation must be text" {:error/type :schema/unsupported :key k}))))
    (when (contains? s "enum")
      (when-not (and (vector? (get s "enum")) (seq (get s "enum")))
        (throw (ex-info "Schema enum must be non-empty" {:error/type :schema/unsupported}))))
    (doseq [k ["minimum" "maximum" "minItems" "maxItems" "minLength" "maxLength"]
            :when (contains? s k)]
      (when-not (and ((case k ("minimum" "maximum") #{"number" "integer"}
                            ("minItems" "maxItems") #{"array"}
                            ("minLength" "maxLength") #{"string"}) (get s "type"))
                     (number? (get s k))
                     (or (#{"minimum" "maximum"} k)
                         (and (integer? (get s k)) (<= 0 (get s k)))))
        (throw (ex-info "Invalid schema bound" {:error/type :schema/unsupported :key k}))))
    (when (contains? s "required")
      (when-not (and (= "object" (get s "type"))
                     (vector? (get s "required")) (every? string? (get s "required")))
        (throw (ex-info "Invalid required properties" {:error/type :schema/unsupported}))))
    (when (contains? s "additionalProperties")
      (when-not (boolean? (get s "additionalProperties"))
        (throw (ex-info "Only boolean additionalProperties is supported"
                        {:error/type :schema/unsupported}))))
    (when (contains? s "properties")
      (when-not (and (= "object" (get s "type")) (map? (get s "properties")))
        (throw (ex-info "Invalid properties" {:error/type :schema/unsupported})))
      (doseq [child (vals (get s "properties"))] (assert-schema! child)))
    (when (contains? s "items")
      (when-not (= "array" (get s "type"))
        (throw (ex-info "items requires array" {:error/type :schema/unsupported})))
      (assert-schema! (get s "items")))
    schema))

(defn- type-matches? [t x]
  (case t
    "object" (map? x) "array" (vector? x) "string" (string? x)
    "integer" (integer? x) "number" (number? x) "boolean" (boolean? x)
    "null" (nil? x) false))

(declare check-value)

(defn- check-value [s x path]
  (let [error (fn [code] {:path path :code code})]
    (if-not (type-matches? (get s "type") x)
      [(error :type)]
      (vec
       (concat
        (when (and (contains? s "enum") (not (some #(= x %) (get s "enum"))))
          [(error :enum)])
        (for [[k pred value] [["minimum" < (when (number? x) x)]
                             ["maximum" > (when (number? x) x)]
                             ["minLength" < (when (string? x) (count x))]
                             ["maxLength" > (when (string? x) (count x))]
                             ["minItems" < (when (vector? x) (count x))]
                             ["maxItems" > (when (vector? x) (count x))]]
              :when (and (some? value) (contains? s k) (pred value (get s k)))]
          (error (keyword k)))
        (when (map? x)
          (concat
           (for [k (get s "required") :when (not (contains? x k))]
             {:path (conj path k) :code :required})
           (for [k (sort (keys x))
                 :when (and (false? (get s "additionalProperties"))
                            (not (contains? (get s "properties") k)))]
             {:path (conj path k) :code :additional-property})
           (mapcat (fn [[k child]]
                     (when (contains? x k) (check-value child (get x k) (conj path k))))
                   (sort-by key (get s "properties")))))
        (when (and (vector? x) (get s "items"))
          (mapcat (fn [i v] (check-value (get s "items") v (conj path i)))
                  (range) x)))))))

(defn errors [schema value]
  (assert-schema! schema)
  (check-value (json-value schema) (json-value value) []))

(defn validate! [schema value]
  (when-let [problems (seq (errors schema value))]
    (throw (ex-info "Data does not satisfy schema"
                    {:error/type :schema/invalid :problems (vec (take 20 problems))})))
  value)
