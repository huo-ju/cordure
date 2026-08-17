(ns ca.jhuo.cordure.root
  "Immutable Root values and a small in-memory content-addressed store."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set])
  (:import (java.io FileOutputStream OutputStreamWriter)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)))

(defn make-root
  ([type schema content] (make-root type schema content []))
  ([type schema content parents]
   (canonical/assert-edn! content :root/content)
   (canonical/assert-edn! parents :root/parents)
   (let [semantic {:root/type type
                   :root/schema schema
                   :root/content (canonical/canonical-value content)}]
     (assoc semantic
            :root/id (canonical/content-id :root semantic)
            :root/parents (vec parents)))))

(defprotocol RootStore
  (put-root! [store root])
  (get-root [store root-id])
  (all-roots [store]))

(defrecord MemoryRootStore [roots]
  RootStore
  (put-root! [_ root]
    (canonical/assert-edn! root :root)
    (let [expected (:root/id (make-root (:root/type root)
                                        (:root/schema root)
                                        (:root/content root)
                                        (:root/parents root)))]
      (when-not (= expected (:root/id root))
        (throw (ex-info "Root id does not match its content"
                        {:error/type :root/hash-mismatch
                         :expected expected
                         :actual (:root/id root)})))
      (swap! roots
             (fn [stored]
              (if-let [old (get stored (:root/id root))]
                 (if (= (dissoc old :root/parents) (dissoc root :root/parents))
                   stored
                   (throw (ex-info "Immutable root id already has different data"
                                   {:error/type :root/immutable})))
                 (assoc stored (:root/id root) root))))
      (:root/id root)))
  (get-root [_ root-id]
    (when-let [value (get @roots root-id)]
      (canonical/assert-edn! value :stored-root)
      (let [expected (:root/id (make-root (:root/type value) (:root/schema value)
                                          (:root/content value) (:root/parents value)))]
        (when-not (= root-id expected (:root/id value))
          (throw (ex-info "Stored Root content is corrupt"
                          {:error/type :root/hash-mismatch :root/id root-id
                           :expected expected})))
        value)))
  (all-roots [store]
    (mapv #(get-root store %) (keys @roots))))

(defn memory-root-store []
  (->MemoryRootStore (atom {})))

(defn- atomic-spit! [file content]
  (let [file (io/file file)
        _ (.mkdirs (.getParentFile file))
        temp (io/file (.getParentFile file)
                      (str "." (.getName file) ".tmp-" (System/nanoTime)))]
    (with-open [stream (FileOutputStream. temp)
                writer (OutputStreamWriter. stream StandardCharsets/UTF_8)]
      (.write writer content)
      (.flush writer)
      (.sync (.getFD stream)))
    (Files/move (.toPath temp) (.toPath file)
                (into-array StandardCopyOption
                            [StandardCopyOption/ATOMIC_MOVE
                             StandardCopyOption/REPLACE_EXISTING]))))

(defrecord FileRootStore [directory]
  RootStore
  (put-root! [_ root]
    (canonical/assert-edn! root :root)
    (let [expected (:root/id (make-root (:root/type root) (:root/schema root)
                                        (:root/content root) (:root/parents root)))
          file (io/file directory (str expected ".edn"))]
      (when-not (= expected (:root/id root))
        (throw (ex-info "Root id does not match content"
                        {:error/type :root/hash-mismatch})))
      (if (.exists file)
        (when-not (= (dissoc (edn/read-string (slurp file)) :root/parents)
                     (dissoc root :root/parents))
          (throw (ex-info "Immutable root differs on disk"
                          {:error/type :root/immutable})))
        (atomic-spit! file (pr-str root)))
      (:root/id root)))
  (get-root [_ root-id]
    (let [file (io/file directory (str root-id ".edn"))]
      (when (.exists file)
        (let [value (edn/read-string (slurp file))
              _ (canonical/assert-edn! value :stored-root)
              expected (:root/id (make-root (:root/type value) (:root/schema value)
                                            (:root/content value) (:root/parents value)))]
          (when-not (= root-id expected (:root/id value))
            (throw (ex-info "Stored Root content is corrupt"
                            {:error/type :root/hash-mismatch :root/id root-id
                             :expected expected})))
          value))))
  (all-roots [store]
    (mapv #(get-root store (subs (.getName %1) 0 (- (count (.getName %1)) 4)))
          (filter #(and (.isFile %)
                        (.endsWith (.getName %) ".edn")
                        (not (.startsWith (.getName %) ".")))
                  (file-seq (io/file directory))))))

(defn file-root-store [directory]
  (.mkdirs (io/file directory))
  (->FileRootStore directory))

(defprotocol BlobStore
  (put-blob! [store bytes])
  (get-blob [store blob-id])
  (all-blob-ids [store]))

(defrecord MemoryBlobStore [blobs]
  BlobStore
  (put-blob! [_ bytes]
    (let [bytes (if (string? bytes) (.getBytes ^String bytes "UTF-8") bytes)
          id (str "blob:sha256:"
                  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                        ^bytes bytes)]
                    (apply str (map #(format "%02x" (bit-and (int %) 0xff)) digest))))]
      (swap! blobs #(if (contains? % id) % (assoc % id (aclone ^bytes bytes))))
      id))
  (get-blob [_ blob-id]
    (when-let [bytes (get @blobs blob-id)]
      (let [actual (str "blob:sha256:"
                        (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                              ^bytes bytes)]
                          (apply str (map #(format "%02x" (bit-and (int %) 0xff)) digest))))]
        (when-not (= blob-id actual)
          (throw (ex-info "Stored Blob content is corrupt"
                          {:error/type :blob/hash-mismatch :blob/id blob-id
                           :actual actual})))
        (aclone ^bytes bytes))))
  (all-blob-ids [_] (set (keys @blobs))))

(defn memory-blob-store [] (->MemoryBlobStore (atom {})))

(defrecord FileBlobStore [directory]
  BlobStore
  (put-blob! [_ bytes]
    (let [bytes (if (string? bytes) (.getBytes ^String bytes "UTF-8") bytes)
          digest (.digest (java.security.MessageDigest/getInstance "SHA-256") ^bytes bytes)
          id (str "blob:sha256:"
                  (apply str (map #(format "%02x" (bit-and (int %) 0xff)) digest)))
          file (io/file directory id)]
      (when-not (.exists file)
        (let [temp (io/file directory (str "." id ".tmp"))]
          (with-open [out (java.io.FileOutputStream. temp)]
            (.write out ^bytes bytes)
            (.sync (.getFD out)))
          (Files/move (.toPath temp) (.toPath file)
                      (into-array StandardCopyOption
                                  [StandardCopyOption/ATOMIC_MOVE
                                   StandardCopyOption/REPLACE_EXISTING]))))
      id))
  (get-blob [_ blob-id]
    (let [file (io/file directory blob-id)]
      (when (.exists file)
        (let [bytes (Files/readAllBytes (.toPath file))
              digest (.digest (java.security.MessageDigest/getInstance "SHA-256") ^bytes bytes)
              actual (str "blob:sha256:"
                          (apply str (map #(format "%02x" (bit-and (int %) 0xff)) digest)))]
          (when-not (= blob-id actual)
            (throw (ex-info "Stored Blob content is corrupt"
                            {:error/type :blob/hash-mismatch :blob/id blob-id
                             :actual actual})))
          bytes))))
  (all-blob-ids [_]
    (set (map #(.getName %)
              (filter #(and (.isFile %) (.startsWith (.getName %) "blob:sha256:"))
                      (file-seq (io/file directory)))))))

(defn file-blob-store [directory]
  (.mkdirs (io/file directory))
  (->FileBlobStore directory))

(defn reachable-root-ids [store retained-root-ids]
  (loop [pending (seq retained-root-ids) reachable #{}]
    (if-let [id (first pending)]
      (if (contains? reachable id)
        (recur (next pending) reachable)
        (let [root (get-root store id)]
          (recur (concat (next pending) (:root/parents root)) (conj reachable id))))
      reachable)))

(defn gc-memory-roots!
  "Mark-and-sweep for the in-memory Root Store. Returns removed root ids."
  [store retained-root-ids]
  (let [reachable (reachable-root-ids store retained-root-ids)
        existing (set (keys @(:roots store)))
        removed (set/difference existing reachable)]
    (swap! (:roots store) #(apply dissoc % removed))
    removed))

(defn gc-file-roots!
  "Mark-and-sweep for a FileRootStore. Returns removed root ids."
  [store retained-root-ids]
  (let [reachable (reachable-root-ids store retained-root-ids)
        existing (set (map :root/id (all-roots store)))
        removed (set/difference existing reachable)]
    (doseq [root-id removed]
      (Files/deleteIfExists
       (.toPath (io/file (:directory store) (str root-id ".edn")))))
    removed))

(defn referenced-blob-ids
  "Finds content-addressed Blob ids referenced anywhere in retained Roots."
  [roots]
  (letfn [(walk [value]
            (cond
              (and (string? value) (.startsWith ^String value "blob:sha256:"))
              #{value}
              (map? value) (reduce set/union #{} (map walk (concat (keys value)
                                                                    (vals value))))
              (coll? value) (reduce set/union #{} (map walk value))
              :else #{}))]
    (reduce set/union #{} (map (comp walk :root/content) roots))))

(defn gc-memory-blobs!
  [store retained-blob-ids]
  (let [removed (set/difference (all-blob-ids store) (set retained-blob-ids))]
    (swap! (:blobs store) #(apply dissoc % removed))
    removed))

(defn gc-file-blobs!
  [store retained-blob-ids]
  (let [removed (set/difference (all-blob-ids store) (set retained-blob-ids))]
    (doseq [blob-id removed]
      (Files/deleteIfExists (.toPath (io/file (:directory store) blob-id))))
    removed))

(defn workspace-manifest [entries]
  (make-root :workspace-tree :workspace/tree-v1 entries))

(defn apply-pure-step
  "Runs a pure state step and captures both immutable versions as Roots."
  [type schema root step input]
  (let [previous (if (:root/id root)
                   root
                   (make-root type schema root))
        next-content (step (:root/content previous) input)
        _ (canonical/assert-edn! next-content :pure-step-output)
        next-root (make-root type schema next-content [(:root/id previous)])]
    {:previous-root previous
     :next-root next-root}))

(defn diff-roots [root-a root-b]
  (let [a (:root/content root-a)
        b (:root/content root-b)
        ks (set (concat (keys (if (map? a) a {}))
                        (keys (if (map? b) b {}))))]
    (if (and (map? a) (map? b))
      (into {}
            (keep (fn [k]
                    (when-not (= (get a k) (get b k))
                      [k {:before (get a k) :after (get b k)}])))
            ks)
      (when-not (= a b) {:before a :after b}))))
