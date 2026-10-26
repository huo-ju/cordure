(ns ca.jhuo.harness.files
  "Local artifact I/O. Only immutable data crosses into the functional layer."
  (:require [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files Path LinkOption OpenOption StandardOpenOption
            StandardCopyOption CopyOption]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]))

(defn path ^Path [x]
  (cond (instance? Path x) x
        (instance? java.net.URI x) (Path/of ^java.net.URI x)
        :else (Path/of (str x) (make-array String 0))))
(defn utf8 [s] (.getBytes ^String s StandardCharsets/UTF_8))
(defn sha256 [x]
  (.formatHex (java.util.HexFormat/of)
              (.digest (MessageDigest/getInstance "SHA-256")
                       ^bytes (if (string? x) (utf8 x) x))))

(defn sha256-file [p]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (with-open [in (Files/newInputStream (path p) (make-array OpenOption 0))]
      (let [buffer (byte-array 65536)]
        (loop []
          (let [n (.read in buffer)]
            (when (pos? n) (.update digest buffer 0 n) (recur))))))
    (.formatHex (java.util.HexFormat/of) (.digest digest))))

(defn- canonical [x]
  (cond
    (map? x) (into (sorted-map-by #(compare (pr-str %1) (pr-str %2)))
                   (map (fn [[k v]] [(canonical k) (canonical v)])) x)
    (set? x) (into (sorted-set-by #(compare (pr-str %1) (pr-str %2))) (map canonical) x)
    (sequential? x) (mapv canonical x)
    (or (nil? x) (boolean? x) (string? x) (keyword? x) (number? x)) x
    :else (throw (ex-info "Cannot persist an opaque value" {:error/type :store/opaque-value}))))

(defn encode [x] (pr-str (canonical x)))
(defn decode [s] (edn/read-string {:readers {} :default (fn [_ _]
                                                       (throw (ex-info "Unknown stored tag"
                                                                       {:error/type :store/format})))} s))
(defn digest [x] (sha256 (encode x)))

(defn mkdirs! ^Path [p]
  (Files/createDirectories (path p) (make-array FileAttribute 0)))

(defn sync-directory! [p]
  (with-open [c (FileChannel/open (path p) (into-array OpenOption [StandardOpenOption/READ]))]
    (.force c true)))

(defn write-new! [p content]
  (let [p (path p) bytes (utf8 content)]
    (with-open [c (FileChannel/open p (into-array OpenOption
                                                [StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE]))]
      (let [b (ByteBuffer/wrap bytes)]
        (while (.hasRemaining b) (.write c b)))
      (.force c true))
    p))

(defn publish-directory! [temporary destination]
  (Files/move (path temporary) (path destination)
              (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
  (sync-directory! (.getParent (path destination)))
  (path destination))

(defn read-bounded [p max-bytes]
  (let [p (path p)]
    (when-not (Files/isRegularFile p (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
      (throw (ex-info "Expected a regular artifact file" {:error/type :artifact/not-regular})))
    (with-open [in (Files/newInputStream p (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
      (let [bytes (.readNBytes in (int (inc max-bytes)))]
        (when (> (alength bytes) max-bytes)
          (throw (ex-info "File exceeds configured limit" {:error/type :artifact/too-large})))
        (String. bytes StandardCharsets/UTF_8)))))

(defn snapshot
  "Read explicit relative paths with trusted task suffixes; reject every symlink."
  ([root relative-paths max-bytes] (snapshot root relative-paths max-bytes [".clj"]))
  ([root relative-paths max-bytes suffixes]
  (let [root (.toRealPath (path root) (make-array LinkOption 0))
        total (atom 0)]
    (mapv
     (fn [relative]
       (let [p (path relative)]
         (when (or (.isAbsolute p) (str/blank? relative)
                   (some #{".." "."} (str/split relative #"/"))
                   (not-any? #(str/ends-with? relative %) suffixes))
           (throw (ex-info "Invalid workspace source path" {:error/type :snapshot/path})))
         (let [target (.resolve root p)]
           (loop [node target]
             (when-not (= node root)
               (when (or (nil? node) (Files/isSymbolicLink node))
                 (throw (ex-info "Symlink source paths are not admitted"
                                 {:error/type :snapshot/symlink})))
               (recur (.getParent node))))
           (let [content (read-bounded target (- max-bytes @total))]
             (swap! total + (alength (utf8 content)))
             {:path relative :content content}))))
     relative-paths))))
