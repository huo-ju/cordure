(ns ca.jhuo.cordure.canonical
  "Stable, content-addressed representations used by programs, roots and events."
  (:require [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.nio ByteBuffer)
           (java.nio.charset CharacterCodingException CodingErrorAction
                             StandardCharsets)
           (java.security MessageDigest)
           (java.util Arrays)))

(def canonicalizer-version 3)

(defn- stable-compare [a b]
  (compare (pr-str a) (pr-str b)))

(declare canonical-value)

(defn canonical-value
  "Removes metadata and recursively orders maps and sets before serialization."
  [value]
  (cond
    ;; Strings are durable values, not identifiers that may be silently
    ;; normalized. Preserving their exact code points makes the in-memory and
    ;; encoded Journal representations agree on equality and replay.
    (string? value) value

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

(defn- strict-utf8-bytes
  "Encodes a String without the JDK encoder's replacement-byte fallback."
  [^String value]
  (try
    (let [encoder (doto (.newEncoder StandardCharsets/UTF_8)
                    (.onMalformedInput CodingErrorAction/REPORT)
                    (.onUnmappableCharacter CodingErrorAction/REPORT))
          buffer (.encode encoder (java.nio.CharBuffer/wrap value))
          result (byte-array (.remaining buffer))]
      (.get buffer result)
      result)
    (catch CharacterCodingException error
      (throw (ex-info "Canonical EDN is not losslessly encodable as UTF-8"
                      {:error/type :canonical/utf8-fixed-point}
                      error)))))

(defn canonical-bytes
  "Returns the sole byte representation admitted for durable hashing/storage.
   The canonical printer, strict UTF-8 transport and EDN reader must form one
   value-preserving fixed point."
  [value]
  (let [encoded-text (canonical-edn value)
        payload (strict-utf8-bytes encoded-text)
        decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        decoded-text (str (.decode decoder (ByteBuffer/wrap payload)))
        decoded-value (try
                        (edn/read-string decoded-text)
                        (catch Exception error
                          (throw (ex-info "Canonical EDN is not reader-stable"
                                          {:error/type
                                           :canonical/reader-fixed-point}
                                          error))))]
    (when-not (and (= encoded-text decoded-text)
                   (= value decoded-value))
      (throw (ex-info "Durable value is not a canonical byte fixed point"
                      {:error/type :canonical/byte-fixed-point})))
    payload))

(defn byte-fixed-point?
  [value]
  (try
    (canonical-bytes value)
    true
    (catch Exception _ false)))

(defn sha256 [value]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (canonical-bytes value))]
    (apply str (map #(format "%02x" (bit-and (int %) 0xff)) digest))))

(defn sha256-bytes
  "Hashes an already-encoded byte array without interpreting its contents."
  [^bytes value]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") value)]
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
  (let [marker (str (name prefix) ":sha256:")]
    (and (string? value)
         (str/starts-with? value marker)
         (boolean (re-matches #"[0-9a-f]{64}"
                              (subs value (count marker)))))))

(def ^:private scalar-edn-classes
  ;; Use a closed representation set. In particular, number? accepts arbitrary
  ;; java.lang.Number subclasses whose conversion/printing methods execute host
  ;; code. These are precisely the scalar representations emitted by Clojure's
  ;; EDN reader and used by Cordure's data model.
  #{java.lang.Boolean java.lang.String java.lang.Character
    clojure.lang.Keyword clojure.lang.Symbol
    java.lang.Byte java.lang.Short java.lang.Integer java.lang.Long
    java.lang.Double
    java.math.BigInteger java.math.BigDecimal
    clojure.lang.BigInt clojure.lang.Ratio})

(def ^:private vector-edn-classes
  #{clojure.lang.PersistentVector clojure.lang.APersistentVector$SubVector})

(def ^:private map-edn-classes
  ;; Sorted/custom maps are deliberately excluded: their Comparator can run
  ;; while a value is traversed or canonicalized.
  #{clojure.lang.PersistentArrayMap clojure.lang.PersistentHashMap})

(def ^:private set-edn-classes
  #{clojure.lang.PersistentHashSet})

(defn- exact-class-in? [classes value]
  (and (some? value) (contains? classes (class value))))

(defn strict-vector-representation?
  "Checks the exact inert vector representation without traversing it."
  [value]
  (exact-class-in? vector-edn-classes value))

(defn- default-sorted-collection? [value]
  (when (or (= clojure.lang.PersistentTreeMap (class value))
            (= clojure.lang.PersistentTreeSet (class value)))
    (let [cmp (.comparator ^clojure.lang.Sorted value)]
      (or (= clojure.lang.RT$DefaultComparator (class cmp))
          ;; canonical-value creates sorted collections with this private,
          ;; immutable comparator. No caller-supplied Comparator is admitted.
          (identical? cmp stable-compare)))))

(defn strict-map-representation?
  "Checks only the top-level map representation, without traversing entries or
   invoking a caller-provided comparator."
  [value]
  (or (exact-class-in? map-edn-classes value)
      (and (= clojure.lang.PersistentTreeMap (class value))
           (default-sorted-collection? value))))

(def ^:private list-edn-classes
  ;; Cons is deliberately excluded. A Cons cell can have a LazySeq tail, so
  ;; even asking whether all its members are EDN can execute caller host code.
  #{clojure.lang.PersistentList clojure.lang.PersistentList$EmptyList})

(defn- scalar-fixed-point?
  "True only when printer, strict UTF-8 transport and reader preserve a scalar
   exactly. This rejects constructed symbolic names and unpaired UTF-16
   surrogates before either Journal backend or content hashing can observe
   replacement bytes."
  [value]
  (byte-fixed-point? value))

(defn- scalar-edn-value? [value]
  ;; Durable scalar admission is the fixed-point subset of the canonical
  ;; encoder/EDN reader pair. Float is excluded because the EDN reader rebuilds
  ;; it as Double, and non-finite Doubles are excluded because NaN is not equal
  ;; to itself (while infinities are deliberately kept outside the portable
  ;; durable domain as well). This predicate is shared by MemoryJournal and
  ;; FileJournal admission, so backend choice cannot change command semantics.
  (or (nil? value)
      (and (exact-class-in? scalar-edn-classes value)
           (cond
             (= java.lang.Double (class value))
             (Double/isFinite ^double value)

             :else (scalar-fixed-point? value)))))

(defn- metadata-free?
  "Metadata is outside EDN value equality and may not cross a kernel boundary."
  [value]
  (or (not (instance? clojure.lang.IObj value))
      (nil? (meta value))))

(defn edn-value?
  "True only for Cordure's closed, realized persistent EDN representation.
   Rejection is by exact host class before any collection traversal."
  [value]
  (cond
    (scalar-edn-value? value) (metadata-free? value)
    (exact-class-in? vector-edn-classes value)
    (and (metadata-free? value) (every? edn-value? value))
    (strict-map-representation? value)
    (and (metadata-free? value)
         (every? (fn [[k v]] (and (edn-value? k) (edn-value? v))) value))
    (exact-class-in? set-edn-classes value)
    (and (metadata-free? value) (every? edn-value? value))
    (= clojure.lang.PersistentTreeSet (class value))
    (and (metadata-free? value) (default-sorted-collection? value)
         (every? edn-value? value))
    (exact-class-in? list-edn-classes value)
    (and (metadata-free? value) (every? edn-value? value))
    :else false))

(defn- first-non-edn [value path]
  (cond
    (and (scalar-edn-value? value) (metadata-free? value)) nil
    (and (instance? clojure.lang.IObj value) (some? (meta value)))
    {:path path :invalid/metadata true}
    (or (exact-class-in? vector-edn-classes value)
        (exact-class-in? list-edn-classes value)
        (exact-class-in? set-edn-classes value)
        (and (= clojure.lang.PersistentTreeSet (class value))
             (default-sorted-collection? value)))
    (some identity (map-indexed #(first-non-edn %2 (conj path %1)) value))
    (strict-map-representation? value)
    (some (fn [[k v]]
            (or (first-non-edn k (conj path :map-key))
                (first-non-edn v (conj path k))))
          value)
    :else {:path path :invalid/class (some-> value class str)}))

(defn assert-edn! [value context]
  (when-not (edn-value? value)
    (throw (ex-info "Value contains a non-EDN host handle"
                    {:error/type :kernel/raw-handle :context context
                     :class (some-> value class str)
                     :invalid (first-non-edn value [])})))
  value)

(defn strict-edn-value?
  "Checks a realized persistent EDN tree without traversing lazy/ambient host
   sequences. This is the pre-authentication shape gate for deployment input;
   unlike `edn-value?`, arbitrary ISeq values are never realized."
  [value]
  (cond
    (scalar-edn-value? value) (metadata-free? value)
    (exact-class-in? vector-edn-classes value)
    (and (metadata-free? value) (every? strict-edn-value? value))
    (strict-map-representation? value)
    (and (metadata-free? value)
         (every? (fn [[k v]] (and (strict-edn-value? k)
                                  (strict-edn-value? v))) value))
    (exact-class-in? set-edn-classes value)
    (and (metadata-free? value) (every? strict-edn-value? value))
    (exact-class-in? list-edn-classes value)
    (and (metadata-free? value) (every? strict-edn-value? value))
    (= clojure.lang.PersistentTreeSet (class value))
    (and (metadata-free? value) (default-sorted-collection? value)
         (every? strict-edn-value? value))
    :else false))

(defn inert-edn-value?
  "The same non-evaluating representation gate as strict-edn-value?, while
   permitting reader/compiler metadata that a trusted normalization step will
   erase before durability. Cons and lazy/ambient sequences remain forbidden."
  [value]
  (cond
    (scalar-edn-value? value) true
    (exact-class-in? vector-edn-classes value)
    (every? inert-edn-value? value)
    (strict-map-representation? value)
    (every? (fn [[k v]] (and (inert-edn-value? k)
                              (inert-edn-value? v))) value)
    (exact-class-in? set-edn-classes value)
    (every? inert-edn-value? value)
    (exact-class-in? list-edn-classes value)
    (every? inert-edn-value? value)
    (= clojure.lang.PersistentTreeSet (class value))
    (and (default-sorted-collection? value)
         (every? inert-edn-value? value))
    :else false))

(defn assert-inert-edn!
  [value context]
  (when-not (inert-edn-value? value)
    (throw (ex-info "Value is not an inert persistent EDN representation"
                    {:error/type :kernel/non-inert-edn
                     :context context :class (some-> value class str)})))
  value)

(defn assert-strict-edn!
  [value context]
  (when-not (strict-edn-value? value)
    (throw (ex-info "Value is not a realized persistent EDN tree"
                    {:error/type :kernel/non-strict-edn
                     :context context :class (some-> value class str)})))
  value)

(defn read-canonical-bytes
  "Decodes one durable EDN value from its original bytes. Malformed UTF-8 and
   any alternate textual representation (whitespace, ordering or replacement
   encoding) are rejected even when a surrounding checksum was recomputed."
  [^bytes payload context]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        text (try
               (str (.decode decoder (ByteBuffer/wrap payload)))
               (catch CharacterCodingException error
                 (throw (ex-info "Durable payload is not strict UTF-8"
                                 {:error/type :canonical/invalid-utf8
                                  :context context}
                                 error))))
        value (try
                (edn/read-string text)
                (catch Exception error
                  (throw (ex-info "Durable payload is not EDN"
                                  {:error/type :canonical/invalid-edn
                                   :context context}
                                  error))))]
    (assert-strict-edn! value context)
    (when-not (Arrays/equals payload (canonical-bytes value))
      (throw (ex-info "Durable payload is not the canonical byte encoding"
                      {:error/type :canonical/noncanonical-bytes
                       :context context})))
    value))
