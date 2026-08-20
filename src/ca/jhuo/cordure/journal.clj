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

(def journal-format-version
  "Independent durable container/envelope version. Event migrations cannot
   repair a file until this reader has admitted its frames, so incompatible
   envelope changes must advance this identity instead of reusing event/schema."
  2)

(def ^:private append-batch-keys
  #{:journal/format-version :batch/id :request-key :expected-offset :events :reply})

(def ^:private stored-batch-keys
  (into append-batch-keys [:offset/from :offset/to :batch/hash]))

(def ^:private known-event-types
  "Current Kernel event alphabet. Journal admission owns this closed envelope
   so impossible frames are rejected before Coordinator restore/evolve."
  #{:audit/recorded :broker/request-begun :broker/request-completed
    :broker/route-deleted :broker/route-published :build/registered
    :catalog/trust-root-configured :catalog/trusted :checkpoint/anchored
    :command/cancelled :command/completed :command/issued :command/manual
    :command/result-delivery-reserved :command/result-delivered
    :command/result-manual
    :effect-receipt/claimed :generation/activated :generation/draining
    :generation/failed :generation/ready :generation/release-abandoned
    :generation/release-blocked :generation/release-confirmed
    :generation/release-finalized :generation/release-planned
    :generation/release-retry-planned :generation/released
    :generation/retained :generation/revoked :generation/staged
    :grant/registered :intent/created :intent/dispatched :intent/manual
    :lease/acquired :lease/health-changed :lease/owner-attached
    :lease/owner-detached :lease/readiness-recorded :lease/release-planned
    :lease/release-result :lease/released :outbox/commit-begun
    :outbox/compensation-intent-created :outbox/compensation-planned
    :outbox/compensation-recorded :outbox/discarded
    :outbox/result-recorded :outbox/staged :process/registered
    :process/start-reserved :process/status-changed :process/task-begun
    :process/task-cancelled :process/task-completed :program/registered
    :progress/timed-out :receipt/recorded :recovery/completed
    :recovery/manual :recovery/planned :recovery/step-recorded
    :recovery/step-reserved :request/committed :run/begun :run/cancelled
    :run/completed :stream/closed :stream/opened :transition/planned
    :transition/status-changed})

(def ^:private request-event-keys
  #{:event/type :event/id :event/schema :request-key :reply :command})

(defn batch-id
  "The single identity used by Coordinator append and replay admission."
  [request-key events]
  (canonical/content-id :batch {:request-key request-key :events events}))

(defn- event-body [event]
  (dissoc event :event/id :event/schema))

(defn- assert-event-identities! [request-key events]
  (when-not (vector? events)
    (throw (ex-info "Journal events must be a strict vector"
                    {:error/type :journal/batch-structure})))
  (doseq [[index event] (map-indexed vector events)]
    (when-not (and (map? event)
                   (some? (:event/id event))
                   (contains? #{0 1} (:event/schema event))
                   (keyword? (:event/type event))
                   (contains? known-event-types (:event/type event))
                   (= (:event/id event)
                      (canonical/content-id
                       :event {:request-key request-key :index index
                               :event (event-body event)}))
                   (or (not= :request/committed (:event/type event))
                       (= request-event-keys (set (keys event)))))
      (throw (ex-info "Journal event is outside the current closed envelope"
                      {:error/type :journal/event-schema :event event}))))
  (doseq [event events]
    (when (and (= :audit/recorded (:event/type event))
               (not (and (= #{:event/type :event/id :event/schema :record}
                            (set (keys event)))
                         (map? (:record event)))))
      (throw (ex-info "Journal audit event has an invalid exact payload"
                      {:error/type :journal/event-payload
                       :event/type (:event/type event)}))))
  (let [ids (mapv :event/id events)]
    (when-not (= (count ids) (count (set ids)))
      (throw (ex-info "Journal batch repeats an event identity"
                      {:error/type :journal/duplicate-event-in-batch}))))
  events)

(defn assert-request-envelope!
  "Shared pre/post-migration semantic envelope admission."
  [request-key reply events]
  (assert-event-identities! request-key events)
  (let [events events
        committed (filterv #(= :request/committed (:event/type %)) events)
        request-event (first committed)]
    (when-not (and (= 1 (count committed))
                   (= request-event (peek events))
                   (= request-key (:request-key request-event))
                   (= reply (:reply request-event))
                   (map? (:command request-event)))
      (throw (ex-info "Journal request envelope and committed event diverge"
                      {:error/type :journal/request-envelope
                       :request-key request-key})))
    events))

(defn- assert-append-batch! [batch]
  (canonical/assert-strict-edn! batch :journal-append-batch)
  (when-not (and (map? batch)
                 (= append-batch-keys (set (keys batch)))
                 (some? (:request-key batch))
                 (nat-int? (:expected-offset batch))
                 (= (:batch/id batch)
                    (batch-id (:request-key batch) (:events batch))))
    (throw (ex-info "Journal append batch is outside its exact grammar"
                    {:error/type :journal/batch-structure})))
  (assert-request-envelope! (:request-key batch) (:reply batch)
                            (:events batch))
  batch)

(defn prepare-batch [batch]
  (canonical/assert-strict-edn! batch :journal-batch)
  (assert-event-identities! (:request-key batch) (:events batch))
  (let [semantic (dissoc batch :batch/hash)]
    (assoc semantic :batch/hash (canonical/sha256 semantic))))

(defn valid-batch? [batch]
  (and (map? batch)
       (= (:batch/hash batch)
          (canonical/sha256 (dissoc batch :batch/hash)))))

(defn- checkpoint-anchor-batch? [batch]
  (some #(and (= :checkpoint/anchored (:event/type %))
              (= (:offset/from batch) (:journal/offset %)))
        (:events batch)))

(defn- admit-stored-batch
  "Shared append/replay structural admission. Returns the next journal index;
   impossible histories never enter Memory/File state."
  [journal-state batch]
  (canonical/assert-strict-edn! batch :journal-stored-batch)
  (when-not (= journal-format-version (:journal/format-version batch))
    (throw (ex-info
            "Journal format is incompatible with this runtime; preserve the file and use an explicit upgrader"
            {:error/type :journal/format-unsupported
             :expected journal-format-version
             ;; Batches before the command-witness envelope had no independent
             ;; marker. They are format 1, not a corrupt format-2 tail.
             :actual (or (:journal/format-version batch) 1)
             :journal/nondestructive? true})))
  (let [events (:events batch)
        event-ids (set (map :event/id events))
        from (:offset/from batch)
        to (:offset/to batch)
        first? (empty? (:batches journal-state))
        current (:offset journal-state)]
    (when-not (and (map? batch)
                   (= stored-batch-keys (set (keys batch)))
                   (some? (:request-key batch))
                   (nat-int? (:expected-offset batch))
                   (nat-int? from)
                   (nat-int? to)
                   (= (:expected-offset batch) from)
                   (= to (+ from (count events)))
                   (= (:batch/id batch)
                      (batch-id (:request-key batch) events))
                   (valid-batch? batch)
                   (if first?
                     (or (zero? from) (checkpoint-anchor-batch? batch))
                     (= current from)))
      (throw (ex-info "Journal stored batch is structurally impossible"
                      {:error/type :journal/batch-structure
                       :batch/id (:batch/id batch)})))
    (assert-request-envelope! (:request-key batch) (:reply batch) events)
    (when (contains? (:requests journal-state) (:request-key batch))
      (throw (ex-info "Journal request identity repeats across batches"
                      {:error/type :journal/duplicate-request
                       :request-key (:request-key batch)})))
    (let [duplicates (set/intersection event-ids (:event-ids journal-state))]
      (when (seq duplicates)
        (throw (ex-info "Journal event identity repeats across batches"
                        {:error/type :journal/duplicate-event
                         :event/ids duplicates}))))
    (-> journal-state
        (assoc :offset to)
        (update :event-ids into event-ids)
        (update :batches conj batch)
        (assoc-in [:requests (:request-key batch)] batch))))

(defn- append-to-state [journal-state batch]
  (assert-append-batch! batch)
  (let [expected (:expected-offset batch)
        current (:offset journal-state)]
    (if-let [prior (get-in journal-state [:requests (:request-key batch)])]
      [journal-state {:status :duplicate :batch prior}]
      (do
        (when-not (= expected current)
          (throw (ex-info "Journal offset changed"
                          {:error/type :journal/offset-conflict
                           :expected expected :actual current})))
        (let [event-count (count (:events batch))
              stored (prepare-batch
                      (assoc batch
                             :offset/from current
                             :offset/to (+ current event-count)))
              next-state (admit-stored-batch journal-state stored)]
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

(defn- stable-payload-bytes [value context]
  (canonical/assert-strict-edn! value context)
  (let [payload (canonical/canonical-bytes value)
        decoded (edn/read-string (String. payload StandardCharsets/UTF_8))]
    (canonical/assert-strict-edn! decoded context)
    (when-not (= value decoded)
      (throw (ex-info "Stable EDN payload does not round-trip"
                      {:error/type :journal/encoding-roundtrip
                       :context context})))
    payload))

(defn- encode-frame [batch]
  (let [payload (stable-payload-bytes batch :journal-frame)]
    (str (canonical/sha256-bytes payload) " "
         (.encodeToString (Base64/getEncoder) payload) "\n")))

(defn- decode-frame [line]
  (try
    (let [[checksum encoded] (str/split line #" " 2)
          payload-bytes (.decode (Base64/getDecoder) encoded)]
      ;; Authenticate exactly the bytes that were written before parsing them.
      (when (= checksum (canonical/sha256-bytes payload-bytes))
        (let [batch (canonical/read-canonical-bytes payload-bytes
                                                    :journal-frame)]
          (when (valid-batch? batch) batch))))
    (catch Exception _ nil)))

(defn- load-file-state [path]
  (let [file (io/file path)
        loaded
        (if (.exists file)
          (with-open [input (RandomAccessFile. file "rw")]
            (loop [loaded {:offset nil :batches [] :requests {}
                           :event-ids #{}}
                   valid-bytes 0]
              (if-let [line (.readLine input)]
                (let [batch (decode-frame line)]
                  (if batch
                    (let [next-state
                          (try
                            (admit-stored-batch loaded batch)
                            (catch clojure.lang.ExceptionInfo error
                              (if (= :journal/format-unsupported
                                     (:error/type (ex-data error)))
                                (throw error)
                                ::invalid))
                            (catch Exception _ ::invalid))]
                      (if (= ::invalid next-state)
                        (do (.setLength input valid-bytes) loaded)
                        (recur next-state (.getFilePointer input))))
                    (do (.setLength input valid-bytes) loaded)))
                loaded)))
          {:offset nil :batches [] :requests {} :event-ids #{}})]
    (update loaded :offset #(or % 0))))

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
                          (canonical/sha256 (dissoc checkpoint :checkpoint/hash)))
        payload (stable-payload-bytes checkpoint :checkpoint)]
    (with-open [stream (FileOutputStream. temp)
                writer (OutputStreamWriter. stream StandardCharsets/UTF_8)]
      (.write writer (String. payload StandardCharsets/UTF_8))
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
    (let [payload (Files/readAllBytes (.toPath (io/file path)))
          checkpoint (canonical/read-canonical-bytes payload :checkpoint)]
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
          selected-index
          (first (keep-indexed
                  (fn [index batch]
                    (when (or (= batch last-batch)
                              (> (:offset/to batch) checkpoint-offset)
                              (retain? batch))
                      index))
                  all))
          selected-index
          (if (and selected-index
                   (pos? selected-index)
                   (not (checkpoint-anchor-batch? (nth all selected-index))))
            0 selected-index)
          retained (if selected-index (subvec (vec all) selected-index) [])
          validated-state
          (reduce admit-stored-batch
                  {:offset nil :batches [] :requests {} :event-ids #{}}
                  retained)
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
              (update validated-state :offset
                      #(or % checkpoint-offset)))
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
