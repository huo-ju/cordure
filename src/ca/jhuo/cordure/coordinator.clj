(ns ca.jhuo.cordure.coordinator
  "Single-writer coordinator: decide, durable append, evolve, then reply."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.telemetry :as telemetry])
  (:import (java.util IdentityHashMap)))

(defrecord Coordinator [journal state lock telemetry require-progress-contract?])

(defonce ^:private dispatcher-authorities
  ;; Identity, not EDN equality, is the capability property.  The table and
  ;; issuer are private implementation details used only by the Dispatcher
  ;; composition root; no token is stored in Coordinator or Journal data.
  (IdentityHashMap.))

(defonce ^:private application-authorities
  ;; Short-lived non-EDN capabilities bind a result delivery transaction to
  ;; this Coordinator writer epoch and one durable application authority.
  (IdentityHashMap.))

(defonce ^:private active-journal-runtimes (IdentityHashMap.))

(defn- journal-events [journal]
  (mapcat :events (journal/read-batches journal 0 nil)))

(defn- journal-trust-anchor
  "Reads the deployment trust anchor from Journal events, never from a caller
   supplied checkpoint. Compacted Journals retain the checkpoint anchor that
   copies the already-authorized commitment/root."
  [journal]
  (let [anchors
        (keep (fn [event]
                (case (:event/type event)
                  :catalog/trust-root-configured
                  {:bootstrap/authority-id (:bootstrap/authority-id event)
                   :catalog-trust-root/id (:catalog-trust-root/id event)}
                  :checkpoint/anchored
                  (when (and (:bootstrap/authority-id event)
                             (:catalog-trust-root/id event))
                    (select-keys event [:bootstrap/authority-id
                                        :catalog-trust-root/id]))
                  nil))
              (journal-events journal))
        distinct-anchors (set anchors)]
    (when (> (count distinct-anchors) 1)
      (throw (ex-info "Journal contains conflicting deployment trust anchors"
                      {:error/type :catalog/journal-trust-conflict
                       :anchors distinct-anchors})))
    (first distinct-anchors)))

(defn- bootstrap-authority-id [secret]
  (when-not (and (string? secret) (<= 32 (count secret)))
    (throw (ex-info "Bootstrap authority must be a deployment-provided secret"
                    {:error/type :bootstrap/authority-required})))
  (canonical/content-id :bootstrap-authority secret))

(defn- catalog-trust-root-id [catalogs]
  (canonical/content-id :catalog-trust-root
                        (vec (sort-by :catalog/id catalogs))))

(defn- revoke-coordinator-capabilities! [coordinator]
  (locking dispatcher-authorities
    (let [iterator (.iterator (.entrySet dispatcher-authorities))]
      (while (.hasNext iterator)
        (let [entry (.next iterator)]
          (when (identical? coordinator
                            (:coordinator (.getValue entry)))
            (.remove iterator))))))
  (locking application-authorities
    (let [iterator (.iterator (.entrySet application-authorities))]
      (while (.hasNext iterator)
        (let [entry (.next iterator)]
          (when (identical? coordinator
                            (:coordinator (.getValue entry)))
            (.remove iterator)))))))

(defn- active-writer? [coordinator]
  (and (true? (some-> coordinator :runtime/active? deref))
       (locking active-journal-runtimes
         (identical? coordinator
                     (.get active-journal-runtimes (:journal coordinator))))))

(defn- claim-unowned-journal! [coordinator]
  ;; Raw Coordinators remain useful for a fresh development/test Journal, but
  ;; constructing one can never steal a Journal from an existing writer.
  (let [writer-lock (:lock coordinator)]
    (locking writer-lock
      (locking active-journal-runtimes
        (when (and (nil? (.get active-journal-runtimes (:journal coordinator)))
                   (nil? (journal-trust-anchor (:journal coordinator))))
          (.put active-journal-runtimes (:journal coordinator) coordinator)
          (reset! (:runtime/active? coordinator) true)))))
  coordinator)

(defn close-coordinator!
  "Idempotently revokes every runtime-scoped Dispatcher capability. A later
   restart over the same in-process Journal also closes the old Coordinator."
  [coordinator]
  ;; The Coordinator lock is the Journal's writer lock, shared by every
  ;; Coordinator constructed over that Journal object.  Waiting here means
  ;; that after close returns no in-flight command or Adapter effect remains.
  (let [writer-lock (:lock coordinator)]
    (locking writer-lock
      (when (locking active-journal-runtimes
              (identical? coordinator
                          (.get active-journal-runtimes (:journal coordinator))))
        (when-let [active? (:runtime/active? coordinator)]
          (reset! active? false))
        (when-let [dispatcher-ns (find-ns 'ca.jhuo.cordure.dispatcher)]
          (when-let [close-dispatchers
                     (ns-resolve dispatcher-ns 'close-coordinator-dispatchers!)]
            (close-dispatchers coordinator)))
        (revoke-coordinator-capabilities! coordinator)
        (locking active-journal-runtimes
          (when (identical? coordinator
                            (.get active-journal-runtimes (:journal coordinator)))
            (.remove active-journal-runtimes (:journal coordinator)))))))
  coordinator)

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- dispatcher-authority-count []
  (locking dispatcher-authorities (.size dispatcher-authorities)))

(defn- activate-coordinator! [coordinator]
  (let [writer-lock (:lock coordinator)]
    (locking writer-lock
      (locking active-journal-runtimes
        (when-let [prior (.get active-journal-runtimes (:journal coordinator))]
          (when-not (identical? prior coordinator)
            (close-coordinator! prior)))
        (.put active-journal-runtimes (:journal coordinator) coordinator)
        (reset! (:runtime/active? coordinator) true))))
  coordinator)

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- issue-dispatcher-capability!
  [coordinator bootstrap-secret]
  (let [writer-lock (:lock coordinator)]
    (locking writer-lock
    (let [presented (bootstrap-authority-id bootstrap-secret)
          expected (or (:bootstrap/authority-id coordinator)
                       (get-in @(:state coordinator)
                               [:catalog-trust-root :bootstrap/authority-id]))]
      (when-not (= presented expected)
        (throw (ex-info "Dispatcher authority requires deployment bootstrap authority"
                        {:error/type :dispatcher/bootstrap-authority-required}))))
    (when-not (active-writer? coordinator)
      (throw (ex-info "Coordinator runtime epoch is closed"
                      {:error/type :dispatcher/stale-runtime})))
    (let [capability (Object.)]
      (locking dispatcher-authorities
        (.put dispatcher-authorities capability
              {:coordinator coordinator}))
      capability))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- revoke-dispatcher-capability! [coordinator capability]
  (locking dispatcher-authorities
    (when-let [authority (.get dispatcher-authorities capability)]
      (when (identical? coordinator (:coordinator authority))
        (.remove dispatcher-authorities capability))))
  nil)

(defn- assert-dispatcher-capability!
  [coordinator capability]
  (let [authority (locking dispatcher-authorities
                    (.get dispatcher-authorities capability))]
    (when-not (and (identical? (:coordinator authority) coordinator)
                   (active-writer? coordinator))
      (throw (ex-info "Trusted boundary capability is absent or belongs to another Coordinator"
                      {:error/type :receipt/dispatcher-capability-required}))))
  capability)

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- issue-application-capability!
  [coordinator application-authority-id]
  (canonical/assert-strict-edn! application-authority-id
                                :application-authority-id)
  (when-not (active-writer? coordinator)
    (throw (ex-info "Coordinator runtime epoch is closed"
                    {:error/type :application/stale-runtime})))
  (let [capability (Object.)]
    (locking application-authorities
      (.put application-authorities capability
            {:coordinator coordinator
             :application/authority-id application-authority-id}))
    capability))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- revoke-application-capability!
  [coordinator capability]
  (locking application-authorities
    (when-let [authority (.get application-authorities capability)]
      (when (identical? coordinator (:coordinator authority))
        (.remove application-authorities capability))))
  nil)

(defn- assert-application-capability!
  [coordinator capability application-authority-id]
  (let [authority (locking application-authorities
                    (.get application-authorities capability))]
    (when-not (and (identical? coordinator (:coordinator authority))
                   (= application-authority-id
                      (:application/authority-id authority))
                   (active-writer? coordinator))
      (throw (ex-info "Application delivery requires its runtime-scoped capability"
                      {:error/type :application/capability-required}))))
  capability)

(defn- checkpoint-error [message data]
  (throw (ex-info message (assoc data :error/type :checkpoint/unanchored))))

(defn- replay-admitted-batch
  "Re-proves append producibility from the persisted canonical Command witness.
   Migration may change an event only when the migrated command reproduces the
   whole current batch and the outer request reply remains unchanged."
  [state batch migrations current-event-version runtime-context]
  (let [events (mapv #(journal/migrate-event migrations
                                              current-event-version %)
                     (:events batch))
        _ (journal/assert-request-envelope! (:request-key batch)
                                            (:reply batch) events)
        _ (when-not (every? #(= current-event-version (:event/schema %)) events)
            (throw (ex-info "Migrated Journal event is not at current schema"
                            {:error/type :journal/post-migration-envelope
                             :request-key (:request-key batch)})))
        request-event (peek events)
        command (:command request-event)
        ;; Only checkpoint admission observes the rolling Kernel root. Other
        ;; decisions are independent of this derived cache, so replay hashes
        ;; it lazily instead of canonically re-encoding the growing State after
        ;; every batch.
        state (if (= :checkpoint/anchor (:command/type command))
                (assoc state :kernel/root (kernel/state-root state))
                state)
        decision
        (try
          (if (and runtime-context
                   (= :checkpoint/anchor (:command/type command)))
            (checkpoint-schema/decide-anchor-for-replay
             runtime-context state command)
            (kernel/decide state command))
          (catch Exception error
            (throw (ex-info "Journal batch cannot be produced from its prior State"
                            {:error/type :journal/unproducible-batch
                             :request-key (:request-key batch)
                             :command/type (:command/type command)}
                            error))))
        expected-bodies
        (conj (vec (:events decision))
              {:event/type :request/committed
               :request-key (:request-key batch)
               :reply (:reply decision)
               :command command})
        actual-bodies (mapv #(dissoc % :event/id :event/schema) events)]
    (when-not (and (= (:reply batch) (:reply decision))
                   (= expected-bodies actual-bodies))
      (throw (ex-info "Journal events differ from the canonical Kernel decision"
                      {:error/type :journal/unproducible-batch
                       :request-key (:request-key batch)
                       :command/type (:command/type command)})))
    (let [next-state (kernel/validate-next-state state command events)
          next-state (assoc next-state :journal/offset (:offset/to batch))]
      next-state)))

(defn- replay-admitted-batches
  [state batches migrations current-event-version runtime-context]
  (let [replayed
        (reduce (fn [current batch]
                  (replay-admitted-batch current batch migrations
                                         current-event-version runtime-context))
                state batches)]
    (assoc replayed :kernel/root (kernel/state-root replayed))))

(defn- validate-checkpoint!
  [journal checkpoint migrations current-event-version]
  ;; Version compatibility is decided from the envelope before the embedded
  ;; State is traversed, hashed, replayed or installed.
  (when-not (canonical/strict-map-representation? checkpoint)
    (canonical/assert-strict-edn! checkpoint :checkpoint))
  (let [schema-version (:schema/version checkpoint)]
   (when-not (and (contains? #{java.lang.Integer java.lang.Long}
                             (class schema-version))
                  (= kernel/checkpoint-schema-version schema-version))
    (throw (ex-info "Checkpoint schema is not supported by this runtime"
                    {:error/type :checkpoint/schema-unsupported
                     :expected kernel/checkpoint-schema-version
                     :actual schema-version}))))
  (canonical/assert-strict-edn! checkpoint :checkpoint)
  (let [state (:state checkpoint)
        offset (:journal/offset checkpoint)
        state-offset (:journal/offset state)
        state-root (:kernel/root state)
        expected-hash (canonical/sha256 (dissoc checkpoint :checkpoint/hash))
        anchor-batch
        (some (fn [batch]
                (when (some #(and (= :checkpoint/anchored (:event/type %))
                                  (= (:checkpoint/id checkpoint)
                                     (:checkpoint/id %))
                                  (= (:checkpoint/hash checkpoint)
                                     (:checkpoint/hash %)))
                            (:events batch))
                  batch))
              (journal/read-batches journal offset nil))
        anchor-event (some #(when (= :checkpoint/anchored (:event/type %)) %)
                           (:events anchor-batch))]
    (when-not (and (map? state)
                   (pos-int? (:schema/version checkpoint))
                   (nat-int? offset)
                   (= offset state-offset)
                   (= state-root (:kernel/root checkpoint))
                   (= state-root (kernel/state-root state))
                   (= expected-hash (:checkpoint/hash checkpoint)))
      (checkpoint-error "Checkpoint envelope, State root or offset is invalid"
                        {:checkpoint/id (:checkpoint/id checkpoint)}))
    (when-not (and anchor-batch anchor-event
                   (= offset (:offset/from anchor-batch))
                   (= offset (:journal/offset anchor-event))
                   (= state-root (:kernel/root anchor-event))
                   (= (:schema/version checkpoint)
                      (:schema/version anchor-event)))
      (checkpoint-error "Checkpoint is not anchored to this Journal"
                        {:checkpoint/id (:checkpoint/id checkpoint)
                         :journal/offset offset}))
    (let [journal-anchor (journal-trust-anchor journal)
          checkpoint-anchor
          (when (and (:bootstrap/authority-id anchor-event)
                     (:catalog-trust-root/id anchor-event))
            (select-keys anchor-event [:bootstrap/authority-id
                                       :catalog-trust-root/id]))]
      (when-not (= journal-anchor checkpoint-anchor)
        (checkpoint-error "Checkpoint deployment authority differs from Journal"
                          {:checkpoint/id (:checkpoint/id checkpoint)})))
    ;; When the prefix is still present, independently replay it and compare
    ;; the whole State. After compaction, the retained anchor batch is the
    ;; durable commitment to this exact pre-compaction State/root/offset.
    (when-let [first-batch (first (journal/read-batches journal 0 nil))]
      (when (zero? (:offset/from first-batch))
        (let [replayed
              (replay-admitted-batches
               (kernel/initial-state)
               (journal/read-batches journal 0 offset)
               migrations current-event-version nil)]
          (when-not (= state replayed)
            (checkpoint-error "Checkpoint State differs from Journal prefix replay"
                              {:checkpoint/id (:checkpoint/id checkpoint)})))))
    checkpoint))

(defn restore-state
  ([journal] (restore-state journal (kernel/initial-state)))
  ([journal checkpoint]
   (restore-state journal checkpoint {} 1))
  ([journal checkpoint migrations current-event-version]
   (let [checkpoint-envelope? (and (map? checkpoint)
                                   (contains? checkpoint :checkpoint/id)
                                   (contains? checkpoint :state))
         first-batch (first (journal/read-batches journal 0 nil))
         _ (when (and first-batch
                      (pos? (:offset/from first-batch))
                      (not checkpoint-envelope?))
             (checkpoint-error "Compacted Journal requires its anchored checkpoint"
                               {:journal/first-offset (:offset/from first-batch)}))
         _ (when checkpoint-envelope?
             (validate-checkpoint! journal checkpoint migrations
                                   current-event-version))
         _ (when (and (not checkpoint-envelope?)
                      (not= checkpoint (kernel/initial-state)))
             (checkpoint-error "Raw State is not a trusted checkpoint envelope" {}))
         checkpoint-state (if checkpoint-envelope?
                            (:state checkpoint)
                            (kernel/initial-state))
         restored
         (replay-admitted-batches
          checkpoint-state
          (journal/read-batches
           journal (:journal/offset checkpoint-state 0) nil)
          migrations current-event-version nil)]
     (as-> restored state
       (assoc state :journal/offset (journal/last-offset journal))
       (assoc state :kernel/root (kernel/state-root state))))))

(defn- initial-state-for-schema [runtime-context schema-version]
  (let [initial (kernel/initial-state)
        initial-version (checkpoint-schema/state-schema-version initial)]
    (cond
      (= initial-version schema-version) initial
      (and (= checkpoint-schema/legacy-schema-version initial-version)
           (= checkpoint-schema/current-schema-version schema-version))
      (checkpoint-schema/migrate-state runtime-context initial-version
                                       schema-version initial)
      (and (= checkpoint-schema/current-schema-version initial-version)
           (= checkpoint-schema/legacy-schema-version schema-version))
      (checkpoint-schema/project-state-for-schema schema-version initial)
      :else
      (throw (ex-info "No initial State projection exists for checkpoint schema"
                      {:error/type :checkpoint/migration-missing
                       :from initial-version :to schema-version})))))

(defn- validate-checkpoint-for-context!
  [journal checkpoint migrations current-event-version runtime-context]
  ;; Schema admission precedes traversal of the embedded State.
  (when-not (canonical/strict-map-representation? checkpoint)
    (canonical/assert-strict-edn! checkpoint :checkpoint))
  (let [schema-version (:schema/version checkpoint)]
    (when-not (and (contains? #{java.lang.Integer java.lang.Long}
                              (class schema-version))
                   (contains? checkpoint-schema/readable-schema-versions
                              schema-version))
      (throw (ex-info "Checkpoint schema is not supported by this runtime"
                      {:error/type :checkpoint/schema-unsupported
                       :expected checkpoint-schema/readable-schema-versions
                       :actual schema-version}))))
  (canonical/assert-strict-edn! checkpoint :checkpoint)
  (when-not (= checkpoint-schema/checkpoint-envelope-keys
               (set (keys checkpoint)))
    (throw (ex-info "Checkpoint envelope is not exact"
                    {:error/type :checkpoint/state-grammar
                     :actual/keys (set (keys checkpoint))})))
  (let [schema-version (:schema/version checkpoint)
        state (:state checkpoint)
        _ (try
            (checkpoint-schema/assert-state-for-schema!
             runtime-context schema-version state)
            (catch clojure.lang.ExceptionInfo error
              (if (= :checkpoint/state-root (:error/type (ex-data error)))
                (checkpoint-error "Checkpoint State root is invalid"
                                  {:checkpoint/id (:checkpoint/id checkpoint)})
                (throw error))))
        offset (:journal/offset checkpoint)
        state-offset (:journal/offset state)
        state-root (:kernel/root state)
        expected-hash (canonical/sha256 (dissoc checkpoint :checkpoint/hash))
        anchor-batch
        (some (fn [batch]
                (when (some #(and (= :checkpoint/anchored (:event/type %))
                                  (= (:checkpoint/id checkpoint)
                                     (:checkpoint/id %))
                                  (= (:checkpoint/hash checkpoint)
                                     (:checkpoint/hash %)))
                            (:events batch))
                  batch))
              (journal/read-batches journal offset nil))
        anchor-event (some #(when (= :checkpoint/anchored (:event/type %)) %)
                           (:events anchor-batch))]
    (when-not (and (nat-int? offset)
                   (= offset state-offset)
                   (= state-root (:kernel/root checkpoint))
                   (= state-root
                      (checkpoint-schema/state-root-for-schema
                       schema-version state))
                   (= expected-hash (:checkpoint/hash checkpoint)))
      (checkpoint-error "Checkpoint envelope, State root or offset is invalid"
                        {:checkpoint/id (:checkpoint/id checkpoint)}))
    (when-not (and anchor-batch anchor-event
                   (= offset (:offset/from anchor-batch))
                   (= offset (:journal/offset anchor-event))
                   (= state-root (:kernel/root anchor-event))
                   (= schema-version (:schema/version anchor-event)))
      (checkpoint-error "Checkpoint is not anchored to this Journal"
                        {:checkpoint/id (:checkpoint/id checkpoint)
                         :journal/offset offset}))
    (let [journal-anchor (journal-trust-anchor journal)
          checkpoint-anchor
          (when (and (:bootstrap/authority-id anchor-event)
                     (:catalog-trust-root/id anchor-event))
            (select-keys anchor-event [:bootstrap/authority-id
                                       :catalog-trust-root/id]))]
      (when-not (= journal-anchor checkpoint-anchor)
        (checkpoint-error "Checkpoint deployment authority differs from Journal"
                          {:checkpoint/id (:checkpoint/id checkpoint)})))
    (when-let [first-batch (first (journal/read-batches journal 0 nil))]
      (when (zero? (:offset/from first-batch))
        (let [replayed
              (replay-admitted-batches
               (initial-state-for-schema runtime-context schema-version)
               (journal/read-batches journal 0 offset)
               migrations current-event-version runtime-context)]
          (when-not (= state replayed)
            (checkpoint-error
             "Checkpoint State differs from Journal prefix replay"
             {:checkpoint/id (:checkpoint/id checkpoint)})))))
    checkpoint))

(defn restore-state-with-context
  "KS21-C compatibility path. It validates source schema before migration and
   replays historical anchors through a trusted runtime-only Context."
  ([journal runtime-context]
   (restore-state-with-context journal nil {} 1 runtime-context))
  ([journal checkpoint runtime-context]
   (restore-state-with-context journal checkpoint {} 1 runtime-context))
  ([journal checkpoint migrations current-event-version runtime-context]
   (checkpoint-schema/assert-runtime-context! runtime-context)
   (let [checkpoint-envelope? (and (map? checkpoint)
                                   (contains? checkpoint :checkpoint/id)
                                   (contains? checkpoint :state))
         first-batch (first (journal/read-batches journal 0 nil))
         _ (when (and first-batch (pos? (:offset/from first-batch))
                      (not checkpoint-envelope?))
             (checkpoint-error "Compacted Journal requires its anchored checkpoint"
                               {:journal/first-offset (:offset/from first-batch)}))
         _ (when checkpoint-envelope?
             (validate-checkpoint-for-context!
              journal checkpoint migrations current-event-version
              runtime-context))
         source-version (if checkpoint-envelope?
                          (:schema/version checkpoint)
                          checkpoint-schema/current-schema-version)
         source-state (if checkpoint-envelope?
                        (:state checkpoint)
                        (initial-state-for-schema
                         runtime-context checkpoint-schema/current-schema-version))
         checkpoint-state
         (checkpoint-schema/migrate-state
          runtime-context source-version checkpoint-schema/current-schema-version
          source-state)
         restored
         (replay-admitted-batches
          checkpoint-state
          (journal/read-batches
           journal (:journal/offset checkpoint-state 0) nil)
          migrations current-event-version runtime-context)
         restored (assoc restored :journal/offset (journal/last-offset journal))]
     (assoc restored :kernel/root
            (checkpoint-schema/state-root-for-schema
             checkpoint-schema/current-schema-version restored)))))

(defn- coordinator-from-restore [journal restore-fn runtime-context]
  (let [metrics (telemetry/telemetry)]
    (claim-unowned-journal!
     (assoc (->Coordinator journal
                           (atom (telemetry/measure metrics :replay restore-fn))
                           (or (:lock journal) journal) metrics false)
            :runtime/epoch (Object.)
            :runtime/active? (atom false)
            :runtime/require-progress-contract? (atom false)
            :module/runtime-context runtime-context))))

(defn coordinator
  ([journal] (coordinator journal (kernel/initial-state)))
  ([journal checkpoint]
   (coordinator-from-restore journal #(restore-state journal checkpoint) nil))
  ([journal checkpoint migrations current-event-version]
   (coordinator-from-restore
    journal
    #(restore-state journal checkpoint migrations current-event-version)
    nil)))

(defn require-progress-contract
  "Enables the production finite-exit gate without copying the writer object."
  [coordinator]
  (when-not (active-writer? coordinator)
    (throw (ex-info "Only the exact active Coordinator can enable progress gates"
                    {:error/type :coordinator/stale-runtime})))
  (reset! (:runtime/require-progress-contract? coordinator) true)
  coordinator)

(defn read-kernel-state [coordinator]
  @(:state coordinator))

(defn- submit-command-core!
  "Serializes one semantic command. A request key is an idempotency key."
  [coordinator command request-key]
  (canonical/assert-edn! command :coordinator-command)
  (canonical/assert-edn! request-key :coordinator-request-key)
  (let [coordinator-lock (:lock coordinator)]
    (locking coordinator-lock
    (when-not (active-writer? coordinator)
      (throw (ex-info "Coordinator no longer owns this Journal writer epoch"
                      {:error/type :coordinator/stale-runtime})))
    (let [state-offset (:journal/offset @(:state coordinator))
          journal-offset (journal/last-offset (:journal coordinator))]
      (when-not (= state-offset journal-offset)
        (throw (ex-info "Coordinator State is behind the Journal head; replay is required"
                        {:error/type :coordinator/state-journal-diverged
                         :state/offset state-offset
                         :journal/offset journal-offset}))))
    (if-let [prior-reply (or (some-> (journal/batch-by-request
                                      (:journal coordinator) request-key)
                                     :reply)
                             (get-in @(:state coordinator)
                                     [:request-tombstones request-key]))]
      prior-reply
      (let [state @(:state coordinator)
          {:keys [events reply]} (kernel/decide state command)
          events (conj (vec events)
                       {:event/type :request/committed
                        :request-key request-key :reply reply
                        :command command})
          _ (canonical/assert-edn! events :kernel-events)
          _ (canonical/assert-edn! reply :kernel-reply)
          events (mapv (fn [index event]
                         (assoc event
                                :event/id
                                (canonical/content-id :event
                                                      {:request-key request-key
                                                       :index index :event event})
                                :event/schema 1))
                       (range) events)
          validated-state (kernel/validate-next-state state command events)
          _ (progress/assert-spawn-descent! state validated-state command)
          _ (when (true? (some-> coordinator
                                 :runtime/require-progress-contract? deref))
              (progress/assert-finite-exits! validated-state))
          ;; Host interpretation occurs only after idempotency and pure Kernel
          ;; closure admission, but still before any Journal append.
          _ (when (= :build/register (:command/type command))
              (catalog-runtime/verify-build-runtime! (:build command)))
          batch {:journal/format-version journal/journal-format-version
                 :batch/id (journal/batch-id request-key events)
                 :request-key request-key
                 :expected-offset (:journal/offset state)
                 :events events
                 :reply reply}
          _ (checkpoint/reached! :command/validated
                                 {:command/type (:command/type command)
                                  :request-key request-key
                                  :batch/id (:batch/id batch)})
          {:keys [status batch]} (journal/append-batch! (:journal coordinator) batch)]
      (if (= status :duplicate)
        (:reply batch)
        (let [_ (checkpoint/reached! :journal/appended
                                     {:command/type (:command/type command)
                                      :request-key request-key
                                      :batch/id (:batch/id batch)
                                      :offset/to (:offset/to batch)})
              next-offset (:offset/to batch)
              next-state (-> validated-state
                             (assoc :journal/offset next-offset))
              next-state (assoc next-state :kernel/root (kernel/state-root next-state))]
          (reset! (:state coordinator) next-state)
          (checkpoint/reached! :kernel/state-published
                               {:command/type (:command/type command)
                                :request-key request-key
                                :kernel/root (:kernel/root next-state)})
          reply)))))))

(defn submit-command! [coordinator command request-key]
  (when (= :catalog/trust (:command/type command))
    (throw (ex-info "Catalog authorization belongs to trusted runtime bootstrap"
                    {:error/type :catalog/trust-ingress-required})))
  (when (= :catalog/bootstrap (:command/type command))
    (throw (ex-info "Catalog bootstrap requires deployment authority"
                    {:error/type :catalog/bootstrap-authority-required})))
  (when (= :receipt/record (:command/type command))
    (throw (ex-info "Receipts may only enter through the trusted Dispatcher boundary"
                    {:error/type :receipt/trusted-ingress-required})))
  (when (= :inspection/plan (:command/type command))
    (throw (ex-info "Inspection planning requires trusted Dispatcher authority"
                    {:error/type :inspection/trusted-ingress-required})))
  (when (:inspection/trusted-boundary? command)
    (throw (ex-info "Inspection boundary provenance is reserved for Dispatcher"
                    {:error/type :inspection/trusted-source-forbidden})))
  (when (:receipt/trusted-boundary? command)
    (throw (ex-info "Boundary receipt provenance is reserved for Dispatcher"
                    {:error/type :receipt/trusted-source-forbidden})))
  (when (= :generation/release-block (:command/type command))
    (throw (ex-info "Release dispatch failure is reserved for Dispatcher"
                    {:error/type :generation/release-block-internal})))
  (when (= :lease/plan-release (:command/type command))
    (throw (ex-info "Standalone physical release requires trusted lifecycle authority"
                    {:error/type :lease/release-plan-internal})))
  (when (= :checkpoint/anchor (:command/type command))
    (throw (ex-info "Checkpoint anchors require trusted Coordinator ingress"
                    {:error/type :checkpoint/trusted-ingress-required})))
  (when (contains? #{:command/result-delivery-reserve
                     :command/result-delivered
                     :command/result-manual}
                   (:command/type command))
    (throw (ex-info "Command result delivery belongs to trusted Application ingress"
                    {:error/type :command/result-delivery-ingress-required})))
  (when (:application/trusted-boundary? command)
    (throw (ex-info "Application boundary provenance is reserved"
                    {:error/type :application/trusted-source-forbidden})))
  (when (or (= :recovery/plan (:command/type command))
            (and (= :transition/change-status (:command/type command))
                 (= :aborting (:status command))))
    (throw (ex-info "Recovery admission requires trusted lifecycle authority"
                    {:error/type :recovery/trusted-admission-required})))
  (when (and (= :process/change-status (:command/type command))
             (= :stopping (:status command))
             (or (:recovery command) (:recovery/completed-id command)))
    (throw (ex-info "External Process stop Recovery requires trusted Lifecycle admission"
                    {:error/type :process/stop-admission-required})))
  (when (and (= :process/change-status (:command/type command))
             (= :orphaned (:status command)))
    (throw (ex-info "Process orphaning requires trusted absent inspection evidence"
                    {:error/type :process/orphan-inspection-required})))
  (when (contains? #{:recovery/reserve-step :recovery/step-result
                     :recovery/complete :recovery/manual}
                   (:command/type command))
    (throw (ex-info "Recovery execution commands require trusted effect authority"
                    {:error/type :recovery/trusted-ingress-required})))
  (when (and (= :generation/release (:command/type command))
             (not= :external (get-in command [:release/provenance :source])))
    (throw (ex-info "Internal Generation release provenance is reserved for Lifecycle"
                    {:error/type :generation/release-provenance-internal})))
  (let [metric (case (:command/type command)
                 :generation/activate :cutover
                 :run/begin :begin-run
                 :generation/stage :generation-build
                 :coordinator-command)]
    (telemetry/measure (:telemetry coordinator) metric
                       #(submit-command-core! coordinator command request-key))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- submit-internal-generation-release!
  [coordinator command request-key]
  (when-not (and (= :generation/release (:command/type command))
                 (contains? #{:generation-drain :transition-abort}
                            (get-in command [:release/provenance :source])))
    (throw (ex-info "Expected an internal Generation release command"
                    {:error/type :generation/release-provenance-required})))
  (submit-command-core! coordinator command request-key))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- submit-application-delivery-command!
  [coordinator capability application-authority-id command request-key]
  (assert-application-capability! coordinator capability
                                  application-authority-id)
  (when-not (contains? #{:command/result-delivery-reserve
                         :command/result-delivered
                         :command/result-manual}
                       (:command/type command))
    (throw (ex-info "Expected an Application delivery protocol command"
                    {:error/type :application/delivery-command})))
  (submit-command-core!
   coordinator
   (assoc command :application/trusted-boundary? true)
   request-key))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- manualize-late-command!
  [coordinator dispatcher-capability command-id reason evidence request-key]
  (assert-dispatcher-capability! coordinator dispatcher-capability)
  (submit-command-core!
   coordinator {:command/type :command/result-manual
                :command/id command-id :reason reason :evidence evidence
                :application/trusted-boundary? true}
   request-key))

(def ^:dynamic ^:private *startup-runtime-context* nil)

(defn trusted-coordinator
  "Creates a deployment-authorized Coordinator. The secret is never persisted;
   only its content commitment is stored beside an immutable exact Catalog-set
   root. Restart must present the same authority and the same exact set."
  ([journal catalogs bootstrap-secret]
   (trusted-coordinator journal nil nil 1 catalogs bootstrap-secret))
  ([journal checkpoint catalogs bootstrap-secret]
   (trusted-coordinator journal checkpoint nil 1 catalogs bootstrap-secret))
  ([journal checkpoint migrations current-event-version catalogs bootstrap-secret]
   ;; Replay, authority reconciliation, host resolution and writer handoff are
   ;; one Journal-fenced startup transaction.  An old writer cannot append
   ;; between the replay snapshot and activation of the replacement epoch.
   (let [writer-lock (or (:lock journal) journal)]
     (locking writer-lock
       (let [authority-id (bootstrap-authority-id bootstrap-secret)
             durable-anchor (journal-trust-anchor journal)
             _ (when (and durable-anchor
                          (not= authority-id
                                (:bootstrap/authority-id durable-anchor)))
                 (throw (ex-info "Restart authority differs from the Journal anchor"
                                 {:error/type :catalog/trust-root-reconciliation})))
             ;; Do not call seq/vec/sort/hash on attacker-controlled input
             ;; before the durable authority comparison above. Catalog input
             ;; must already be a realized persistent EDN vector/tree.
             _ (when-not (canonical/strict-vector-representation? catalogs)
                 (throw (ex-info "Catalog registry must be a strict EDN vector"
                                 {:error/type :catalog/non-strict-input
                                  :class (some-> catalogs class str)})))
             _ (canonical/assert-strict-edn! catalogs :catalog-registry)
             _ (when (zero? (count catalogs))
                 (throw (ex-info "Catalog registry must not be empty"
                                 {:error/type :catalog/trusted-registry-required})))
             catalogs (vec (sort-by :catalog/id catalogs))
             catalog-map (into {} (map (juxt :catalog/id identity)) catalogs)
             root-id (catalog-trust-root-id catalogs)
             _ (when (and durable-anchor
                          (not= root-id (:catalog-trust-root/id durable-anchor)))
                 (throw (ex-info "Catalog exact set differs from the Journal anchor"
                                 {:error/type :catalog/trust-root-reconciliation
                                  :configured/root root-id
                                  :journal/root
                                  (:catalog-trust-root/id durable-anchor)})))
             _ (doseq [catalog catalogs]
                 (canonical/assert-content-id! :catalog :catalog/id catalog))
             _ (when-not (= (count catalogs) (count catalog-map))
                 (throw (ex-info "Catalog bootstrap contains duplicate identities"
                                 {:error/type :catalog/trust-root-duplicate})))
             artifacts (mapv catalog-runtime/runtime-artifact catalogs)
             runtime-context (or *startup-runtime-context*
                                 (checkpoint-schema/empty-runtime-context))
             _ (checkpoint-schema/assert-context-for-artifacts!
                runtime-context artifacts)
             _ (doseq [artifact artifacts]
                 (catalog-runtime/resolve-runtime-namespaces artifact))
             runtime (if *startup-runtime-context*
                       (coordinator-from-restore
                        journal
                        #(restore-state-with-context
                          journal checkpoint (or migrations {})
                          current-event-version runtime-context)
                        runtime-context)
                       (cond
                         migrations
                         (coordinator journal
                                      (or checkpoint (kernel/initial-state))
                                      migrations current-event-version)
                         checkpoint (coordinator journal checkpoint)
                         :else (coordinator journal)))
             authorized-runtime (assoc runtime :bootstrap/authority-id authority-id)
             persisted (:catalog-trust-root (read-kernel-state runtime))]
         (try
           (when (and persisted
                      (not (and (= authority-id (:bootstrap/authority-id persisted))
                                (= root-id (:catalog-trust-root/id persisted))
                                (= catalog-map
                                   (:trusted-catalogs
                                    (read-kernel-state runtime))))))
             (throw (ex-info "Restart Catalog registry differs from its authenticated exact root"
                             {:error/type :catalog/trust-root-reconciliation
                              :configured/root root-id
                              :persisted/root (:catalog-trust-root/id persisted)})))
           (activate-coordinator! authorized-runtime)
           (when-not persisted
             (submit-command-core!
              authorized-runtime {:command/type :catalog/bootstrap
                                  :catalogs catalogs
                                  :bootstrap/authority-id authority-id
                                  :catalog-trust-root/id root-id}
              (str "catalog-bootstrap:" root-id)))
           authorized-runtime
           (catch Throwable error
             (close-coordinator! authorized-runtime)
             (throw error))))))))

(defn trusted-coordinator-with-context
  "KS21 trusted startup. Context must match authenticated ModuleSpecs before
   replay, State publication, or writer activation."
  ([journal catalogs bootstrap-secret runtime-context]
   (trusted-coordinator-with-context journal nil nil 1 catalogs
                                     bootstrap-secret runtime-context))
  ([journal checkpoint catalogs bootstrap-secret runtime-context]
   (trusted-coordinator-with-context journal checkpoint nil 1 catalogs
                                     bootstrap-secret runtime-context))
  ([journal checkpoint migrations current-event-version catalogs
    bootstrap-secret runtime-context]
   (checkpoint-schema/assert-runtime-context! runtime-context)
   (binding [*startup-runtime-context* runtime-context]
     (trusted-coordinator journal checkpoint migrations current-event-version
                          catalogs bootstrap-secret))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- record-boundary-receipt!
  "Private Dispatcher ingress. The opaque, identity-checked capability is
   issued only while constructing a Dispatcher and never appears in EDN."
  [coordinator capability receipt request-key]
  (assert-dispatcher-capability! coordinator capability)
  (submit-command-core!
   coordinator {:command/type :receipt/record
                :receipt receipt
                :receipt/trusted-boundary? true}
   request-key))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- plan-boundary-inspection!
  "Private Dispatcher ingress for a Kernel-derived inspection workflow."
  [coordinator capability entity-kind entity-id request-key]
  (assert-dispatcher-capability! coordinator capability)
  (submit-command-core!
   coordinator {:command/type :inspection/plan
                :entity/kind entity-kind
                :entity/id entity-id
                :inspection/trusted-boundary? true}
   request-key))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- orphan-inspected-process!
  "Private Dispatcher ingress. Kernel revalidates the durable inspection
   Receipt and derives the Process transition from it."
  [coordinator capability process-id receipt-id request-key]
  (assert-dispatcher-capability! coordinator capability)
  (submit-command-core!
   coordinator {:command/type :process/change-status
                :process/id process-id :status :orphaned
                :inspection/receipt-id receipt-id
                :inspection/trusted-boundary? true}
   request-key))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- record-release-dispatch-failure!
  "Trusted Dispatcher ingress for failures that occur before Adapter effect."
  [coordinator capability command request-key]
  (assert-dispatcher-capability! coordinator capability)
  (when-not (= :generation/release-block (:command/type command))
    (throw (ex-info "Expected a Generation release block command"
                    {:error/type :generation/release-block-command})))
  (submit-command-core! coordinator command request-key))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- submit-recovery-command!
  [coordinator capability command request-key]
  (assert-dispatcher-capability! coordinator capability)
  (when-not (or (contains? #{:recovery/plan :recovery/reserve-step
                             :recovery/step-result :recovery/complete
                             :recovery/manual}
                           (:command/type command))
                (and (= :transition/change-status (:command/type command))
                     (= :aborting (:status command)))
                (and (= :process/change-status (:command/type command))
                     (= :stopping (:status command))
                     (or (:recovery command)
                         (:recovery/completed-id command))))
    (throw (ex-info "Expected a trusted Recovery execution command"
                    {:error/type :recovery/trusted-command})))
  (submit-command-core! coordinator command request-key))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- plan-maintenance-lease-release!
  "Trusted Lifecycle ingress for ownerless maintenance release. Kernel still
   derives the special Intent and pins the acquisition token."
  [coordinator command request-key]
  (when-not (= :lease/plan-release (:command/type command))
    (throw (ex-info "Expected a Lease release plan command"
                    {:error/type :lease/release-plan-command})))
  (submit-command-core! coordinator command request-key))

(defn create-checkpoint! [coordinator checkpoint-id created-at]
  (let [schema-version kernel/checkpoint-schema-version
        writer-lock (:lock coordinator)]
    (locking writer-lock
     (let [state (read-kernel-state coordinator)
        trust (:catalog-trust-root state)
        checkpoint
        {:checkpoint/id checkpoint-id
         :kernel/root (:kernel/root state)
         :journal/offset (:journal/offset state)
         :created-at created-at
         :schema/version schema-version
         :state state}
        checkpoint (assoc checkpoint :checkpoint/hash
                          (canonical/sha256 checkpoint))
        anchor {:checkpoint/id checkpoint-id
                :checkpoint/hash (:checkpoint/hash checkpoint)
                :kernel/root (:kernel/root state)
                :journal/offset (:journal/offset state)
                :schema/version schema-version
                :bootstrap/authority-id (:bootstrap/authority-id trust)
                :catalog-trust-root/id (:catalog-trust-root/id trust)}]
    (submit-command-core!
     coordinator {:command/type :checkpoint/anchor :checkpoint anchor}
     (str "checkpoint-anchor:" checkpoint-id ":" (:checkpoint/hash checkpoint)))
       checkpoint))))
