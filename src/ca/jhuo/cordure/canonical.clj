(ns ca.jhuo.cordure.canonical
  "Stable, content-addressed representations used by programs, roots and events."
  (:require [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.text Normalizer Normalizer$Form)))

(def canonicalizer-version 1)

(defn- stable-compare [a b]
  (compare (pr-str a) (pr-str b)))

(declare canonical-value)

(defn canonical-value
  "Removes metadata and recursively orders maps and sets before serialization."
  [value]
  (cond
    (string? value)
    (Normalizer/normalize ^String value Normalizer$Form/NFC)

    (map? value)
    (into (sorted-map-by stable-compare)
          (map (fn [[k v]] [(canonical-value k) (canonical-value v)]))
          value)

    (set? value)
    (into (sorted-set-by stable-compare) (map canonical-value) value)

    (vector? value)
    (mapv canonical-value value)

    (list? value)
    (apply list (map canonical-value value))

    (seq? value)
    ;; Cons/ISeq values are executable list forms, not vectors. Converting them
    ;; to vectors changes Program semantics even though sequential equality hides
    ;; the bug in ordinary comparisons.
    (apply list (map canonical-value value))

    (instance? clojure.lang.IObj value)
    (with-meta value nil)

    :else value))

(defn canonical-edn [value]
  ;; Content identities must not depend on ambient dynamic printer bindings.
  ;; Executor/worker threads otherwise default `*print-namespace-maps*` to a
  ;; different value than a clojure.main thread and hash identical EDN
  ;; differently.
  (binding [*print-namespace-maps* false
            *print-meta* false
            *print-length* nil
            *print-level* nil
            *print-readably* true]
    (pr-str (canonical-value value))))

(defn sha256 [value]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String (canonical-edn value)
                                   StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and (int %) 0xff)) digest))))

(defn content-id [prefix value]
  (str (name prefix) ":sha256:" (sha256 value)))

(defn with-content-id
  "Associates a content id computed without the identity field itself."
  [prefix id-key value]
  (assoc value id-key (content-id prefix (dissoc value id-key))))

(defn assert-content-id!
  "Rejects corrupted or caller-forged content-addressed values."
  [prefix id-key value]
  (let [actual (get value id-key)
        expected (content-id prefix (dissoc value id-key))]
    (when-not (= expected actual)
      (throw (ex-info "Content id does not match canonical content"
                      {:error/type :content/hash-mismatch
                       :entity prefix :id-key id-key
                       :expected expected :actual actual})))
    value))

(defn content-id? [prefix value]
  (and (string? value)
       (str/starts-with? value (str (name prefix) ":sha256:"))
       (= 64 (count (subs value (count (str (name prefix) ":sha256:")))))))

(defn edn-value?
  "True when a value can cross a durable kernel/worker boundary without a host handle."
  [value]
  (cond
    (or (nil? value) (boolean? value) (string? value) (char? value)
        (keyword? value) (symbol? value) (number? value)) true
    (instance? clojure.lang.LazySeq value) false
    (instance? clojure.lang.ITransientCollection value) false
    (map? value) (every? (fn [[k v]] (and (edn-value? k) (edn-value? v))) value)
    (set? value) (every? edn-value? value)
    (sequential? value) (every? edn-value? value)
    :else false))

(defn assert-edn! [value context]
  (when-not (edn-value? value)
    (throw (ex-info "Value contains a non-EDN host handle"
                    {:error/type :kernel/raw-handle :context context
                     :class (some-> value class str)})))
  value)
