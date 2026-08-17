(ns ca.jhuo.cordure.journal
  "Atomic event batches with in-memory and fsync-backed EDN journal stores."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str])
  (:import (java.io FileOutputStream OutputStreamWriter BufferedWriter)
           (java.io RandomAccessFile)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.util Base64)))

(defprotocol Journal
  (append-batch! [journal batch])
  (read-batches [journal from-offset to-offset])
  (last-offset [journal])
  (batch-by-request [journal request-key]))

(defn prepare-batch [batch]
  (canonical/assert-edn! batch :journal-batch)
  (doseq [event (:events batch)]
    (when-not (and (:event/id event) (:event/schema event))
      (throw (ex-info "Journal event lacks identity or schema version"
                      {:error/type :journal/event-schema :event event}))))
  (let [semantic (dissoc batch :batch/hash)]
    (assoc semantic :batch/hash (canonical/sha256 semantic))))

(defn valid-batch? [batch]
  (= (:batch/hash batch) (canonical/sha256 (dissoc batch :batch/hash))))

(defn- append-to-state [journal-state batch]
  (let [expected (:expected-offset batch)
        current (:offset journal-state)]
    (if-let [prior (get-in journal-state [:requests (:request-key batch)])]
      [journal-state {:status :duplicate :batch prior}]
      (do
        (when-not (= expected current)
          (throw (ex-info "Journal offset changed"
                          {:error/type :journal/offset-conflict
                           :expected expected :actual current})))
        (let [event-ids (set (map :event/id (:events batch)))
              duplicates (set/intersection event-ids (:event-ids journal-state))
              _ (when (seq duplicates)
                  (throw (ex-info "Journal event id already exists"
                                  {:error/type :journal/duplicate-event
                                   :event/ids duplicates})))
              event-count (count (:events batch))
              stored (prepare-batch
                      (assoc batch
                             :offset/from current
                             :offset/to (+ current event-count)))
              next-state (-> journal-state
                             (assoc :offset (+ current event-count))
                             (update :event-ids into event-ids)
                             (update :batches conj stored)
                             (assoc-in [:requests (:request-key batch)] stored))]
          [next-state {:status :appended :batch stored}])))))

(defrecord MemoryJournal [state lock]
  Journal
  (append-batch! [_ batch]
    (locking lock
      (let [[next-state result] (append-to-state @state batch)]
        (reset! state next-state)
        result)))
  (read-batches [_ from-offset to-offset]
    (filterv #(and (<= from-offset (:offset/from %))
                   (or (nil? to-offset) (<= (:offset/to %) to-offset)))
             (:batches @state)))
  (last-offset [_] (:offset @state))
  (batch-by-request [_ request-key] (get-in @state [:requests request-key])))

(defn memory-journal []
  (->MemoryJournal (atom {:offset 0 :batches [] :requests {} :event-ids #{}}) (Object.)))

(defn- encode-frame [batch]
  (let [payload (.getBytes (pr-str batch) StandardCharsets/UTF_8)]
    (str (canonical/sha256 batch) " "
         (.encodeToString (Base64/getEncoder) payload) "\n")))

(defn- decode-frame [line]
  (try
    (let [[checksum encoded] (str/split line #" " 2)
          payload (String. (.decode (Base64/getDecoder) encoded)
                           StandardCharsets/UTF_8)
          batch (edn/read-string payload)]
      (when (and (= checksum (canonical/sha256 batch)) (valid-batch? batch))
        batch))
    (catch Exception _ nil)))

(defn- load-file-state [path]
  (let [file (io/file path)
        {:keys [batches]}
        (if (.exists file)
          (with-open [input (RandomAccessFile. file "rw")]
            (loop [decoded [] expected-offset nil valid-bytes 0]
              (if-let [line (.readLine input)]
                (let [batch (decode-frame line)]
                  (if (and batch (or (nil? expected-offset)
                                     (= expected-offset (:offset/from batch))))
                    (recur (conj decoded batch) (:offset/to batch) (.getFilePointer input))
                    (do (.setLength input valid-bytes)
                        {:batches decoded :valid-bytes valid-bytes})))
                {:batches decoded :valid-bytes valid-bytes})))
          {:batches [] :valid-bytes 0})]
    {:offset (or (:offset/to (last batches)) 0)
     :batches batches
     :requests (into {} (map (juxt :request-key identity)) batches)
     :event-ids (set (mapcat #(map :event/id (:events %)) batches))}))

(defn- durable-append! [path batch]
  (let [file (io/file path)]
    (when-let [parent (.getParentFile file)] (.mkdirs parent))
    (with-open [stream (FileOutputStream. file true)
                writer (BufferedWriter. (OutputStreamWriter. stream StandardCharsets/UTF_8))]
      (.write writer (encode-frame batch))
      (.flush writer)
      (.sync (.getFD stream)))))

(defrecord FileJournal [path state lock]
  Journal
  (append-batch! [_ batch]
    (locking lock
      (let [[next-state result] (append-to-state @state batch)]
        (when (= :appended (:status result))
          (durable-append! path (:batch result))
          (reset! state next-state))
        result)))
  (read-batches [_ from-offset to-offset]
    (filterv #(and (<= from-offset (:offset/from %))
                   (or (nil? to-offset) (<= (:offset/to %) to-offset)))
             (:batches @state)))
  (last-offset [_] (:offset @state))
  (batch-by-request [_ request-key] (get-in @state [:requests request-key])))

(defn file-journal [path]
  (->FileJournal path (atom (load-file-state path)) (Object.)))

(defn write-checkpoint! [path checkpoint]
  (let [target (io/file path)
        parent (or (.getParentFile target) (io/file "."))
        _ (.mkdirs parent)
        temp (io/file parent (str "." (.getName target) ".tmp-" (System/nanoTime)))
        checkpoint (assoc checkpoint :checkpoint/hash
                          (canonical/sha256 (dissoc checkpoint :checkpoint/hash)))]
    (with-open [stream (FileOutputStream. temp)
                writer (OutputStreamWriter. stream StandardCharsets/UTF_8)]
      (.write writer (pr-str checkpoint))
      (.flush writer)
      (.sync (.getFD stream)))
    (checkpoint/reached! :checkpoint/prepared
                         {:checkpoint/id (:checkpoint/id checkpoint)
                          :journal/offset (:journal/offset checkpoint)})
    (Files/move (.toPath temp) (.toPath target)
                (into-array StandardCopyOption
                             [StandardCopyOption/REPLACE_EXISTING
                              StandardCopyOption/ATOMIC_MOVE]))
    (checkpoint/reached! :checkpoint/published
                         {:checkpoint/id (:checkpoint/id checkpoint)
                          :journal/offset (:journal/offset checkpoint)})
    checkpoint))

(defn read-checkpoint [path]
  (when (.exists (io/file path))
    (let [checkpoint (edn/read-string (slurp path))]
      (when-not (= (:checkpoint/hash checkpoint)
                   (canonical/sha256 (dissoc checkpoint :checkpoint/hash)))
        (throw (ex-info "Checkpoint checksum mismatch"
                        {:error/type :checkpoint/corrupt})))
      checkpoint)))

(defn compact-file-journal!
  "Rewrites a FileJournal with batches required after checkpoint-offset plus any
   batch selected by retain?. Caller must persist the checkpoint first."
  [journal checkpoint-offset retain?]
  (let [journal-lock (:lock journal)]
    (locking journal-lock
    (let [all (:batches @(:state journal))
          last-batch (last all)
          retained (filterv #(or (= % last-batch)
                                 (> (:offset/to %) checkpoint-offset)
                                 (retain? %)) all)
          file (io/file (:path journal))
          temp (io/file (or (.getParentFile file) (io/file "."))
                        (str "." (.getName file) ".compact"))]
      (with-open [stream (FileOutputStream. temp)
                  writer (BufferedWriter.
                          (OutputStreamWriter. stream StandardCharsets/UTF_8))]
        (doseq [batch retained] (.write writer (encode-frame batch)))
        (.flush writer)
        (.sync (.getFD stream)))
      (checkpoint/reached! :compaction/prepared
                           {:checkpoint-offset checkpoint-offset
                            :retained (count retained)})
      (Files/move (.toPath temp) (.toPath file)
                  (into-array StandardCopyOption
                              [StandardCopyOption/ATOMIC_MOVE
                               StandardCopyOption/REPLACE_EXISTING]))
      (checkpoint/reached! :compaction/published
                           {:checkpoint-offset checkpoint-offset
                            :retained (count retained)})
      (reset! (:state journal)
              {:offset (or (:offset/to (last all)) checkpoint-offset)
               :batches retained
               :requests (into {} (map (juxt :request-key identity)) retained)
               :event-ids (set (mapcat #(map :event/id (:events %)) retained))})
      {:removed (- (count all) (count retained))
       :retained (count retained)
       :offset (:offset @(:state journal))}))))

(defn migrate-event
  "Applies explicit version-to-version migrations until current-version."
  [migrations current-version event]
  (loop [event event]
    (let [version (:event/schema event)]
      (cond
        (= version current-version) event
        (> version current-version)
        (throw (ex-info "Event schema is newer than this kernel"
                        {:error/type :journal/future-schema :version version}))
        :else
        (if-let [migration (get migrations [(:event/type event) version])]
          (recur (migration event))
          (throw (ex-info "Event schema migration is missing"
                          {:error/type :journal/migration-missing
                           :event/type (:event/type event) :version version})))))))
