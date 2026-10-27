(ns ca.jhuo.harness.external-schema
  "MCP JSON Schema validation, separate from the small package-contract dialect.
  Local acyclic references and linear-time regular expressions are supported;
  remote schemas, dynamic references and unbounded expansion are rejected."
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.schema :as schema]
            [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [com.networknt.schema SchemaRegistry SchemaRegistryConfig Schema InputFormat]
           [com.networknt.schema.dialect Dialects]
           [com.networknt.schema.resource SchemaLoader]
           [com.networknt.schema.regex RegularExpressionFactory RegularExpression]
           [com.google.re2j Pattern]
           [java.util.function Consumer Predicate]))

(def max-schema-bytes 262144)
(def max-value-bytes 1048576)
(def ^:private dialects
  {"https://json-schema.org/draft/2020-12/schema" (Dialects/getDraft202012)
   "https://json-schema.org/draft/2019-09/schema" (Dialects/getDraft201909)
   "http://json-schema.org/draft-07/schema#" (Dialects/getDraft7)
   "http://json-schema.org/draft-06/schema#" (Dialects/getDraft6)
   "http://json-schema.org/draft-04/schema#" (Dialects/getDraft4)})

(defn- fail! [code & [data]]
  (throw (ex-info "External tool schema rejected" (merge {:error/type code} data))))

(defn- rethrow! [error]
  (if-let [data (some #(when (:error/type (ex-data %)) (ex-data %))
                      (take 8 (take-while some? (iterate #(.getCause ^Throwable %) error))))]
    (throw (ex-info "External tool schema rejected" data))
    (fail! :service/schema-invalid)))

(defn- encoded! [value limit]
  (let [text (json/write-str (schema/json-value value))]
    (when (> (alength (files/utf8 text)) limit) (fail! :service/schema-size))
    ;; The same nesting limit applies to programmatically supplied configurations.
    (schema/read-json text)
    text))

(defn- reference [root ref]
  (when-not (and (string? ref) (or (= "#" ref) (str/starts-with? ref "#/")))
    (fail! :service/schema-reference {:reference ref}))
  (if (= "#" ref) root
      (reduce (fn [node token]
                (let [token (-> token (str/replace "~1" "/") (str/replace "~0" "~"))]
                  (cond
                    (and (map? node) (contains? node token)) (get node token)
                    (and (vector? node) (re-matches #"0|[1-9][0-9]*" token)
                         (< (count token) 8) (< (parse-long token) (count node)))
                    (nth node (parse-long token))
                    :else (fail! :service/schema-reference {:reference ref}))))
              root (str/split (subs ref 2) #"/" -1))))

(defn- child-schemas [node]
  (concat
   (mapcat #(vals (get node %)) ["$defs" "definitions" "properties" "patternProperties" "dependentSchemas"])
   (mapcat #(get node %) ["allOf" "anyOf" "oneOf" "prefixItems"])
   (for [key ["additionalProperties" "unevaluatedProperties" "propertyNames" "contains"
              "additionalItems" "unevaluatedItems" "not" "if" "then" "else"]
         :when (contains? node key)] (get node key))
   (when (contains? node "items")
     (let [items (get node "items")] (if (vector? items) items [items])))
   (filter #(or (map? %) (boolean? %)) (vals (get node "dependencies")))))

(defn- bounded-schema! [root]
  (let [visited (atom 0)]
    (letfn [(walk [node refs depth]
              (when (or (> (swap! visited inc) 4096) (> depth 40))
                (fail! :service/schema-complexity))
              (when-not (or (boolean? node) (map? node)) (fail! :service/schema-invalid))
              (when (map? node)
                (when (some #(contains? node %) ["$dynamicRef" "$recursiveRef" "$id" "id" "$anchor" "$dynamicAnchor"])
                  (fail! :service/schema-unsupported))
                (when-let [ref (get node "$ref")]
                  (when (contains? refs ref) (fail! :service/schema-cycle))
                  (walk (reference root ref) (conj refs ref) (inc depth)))
                (doseq [child (child-schemas node)] (walk child refs (inc depth)))))]
      (walk root #{} 0))))

(def ^:private regex-factory
  (reify RegularExpressionFactory
    (getRegularExpression [_ expression]
      (when (> (count expression) 4096) (fail! :service/schema-pattern))
      (let [pattern (try (Pattern/compile expression)
                         (catch Exception _ (fail! :service/schema-pattern)))]
        (reify RegularExpression
          (matches [_ value] (.find (.matcher pattern value))))))))

(defn compile!
  "Compile a bounded schema. Its original vocabulary is never weakened."
  [value]
  (try
    (let [text (encoded! value max-schema-bytes)
          root (schema/json-value value)
          dialect (get dialects (get root "$schema" "https://json-schema.org/draft/2020-12/schema"))
          _ (when-not dialect (fail! :service/schema-dialect))
          _ (bounded-schema! root)
          config (-> (SchemaRegistryConfig/builder) (.regularExpressionFactory regex-factory)
                     (.failFast true) (.build))
          loader (-> (SchemaLoader/builder) (.fetchRemoteResources false)
                     (.block (reify Predicate (test [_ _] true))) (.build))
          registry (SchemaRegistry/withDialect
                    dialect
                    (reify Consumer
                      (accept [_ builder]
                        (.schemaRegistryConfig builder config)
                        (.schemaLoader builder loader))))]
      {:schema value :validator (.getSchema registry text InputFormat/JSON)})
    (catch Exception e
      (rethrow! e))))

(defn validate! [{:keys [^Schema validator]} value]
  (try
    (let [errors (.validate validator (encoded! value max-value-bytes) InputFormat/JSON)]
      (when (seq errors)
        (fail! :service/schema-invalid
               {:problems (mapv (fn [error] {:path (str (.getInstanceLocation error))
                                            :code (.getKeyword error)}) (take 20 errors))})))
    (catch Exception e
      (rethrow! e)))
  value)
