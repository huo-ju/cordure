(ns ca.jhuo.cordure.dispatcher
  "Durable-before-effect Intent dispatcher and crash reconciliation."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.evidence :as evidence]
            [ca.jhuo.cordure.kernel :as kernel])
  (:import (java.util IdentityHashMap)))

(defrecord Dispatcher [coordinator adapters policies])

(defonce ^:private dispatcher-capabilities (IdentityHashMap.))
(defonce ^:private recovery-sessions (IdentityHashMap.))

(def ^:private issue-dispatcher-capability!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'issue-dispatcher-capability!))
(def ^:private record-boundary-receipt!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'record-boundary-receipt!))
(def ^:private submit-module-signal!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'submit-module-signal!))
(def ^:private plan-boundary-inspection!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'plan-boundary-inspection!))
(def ^:private orphan-inspected-process!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'orphan-inspected-process!))
(def ^:private record-release-dispatch-failure!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'record-release-dispatch-failure!))
(def ^:private coordinator-submit-recovery-command!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'submit-recovery-command!))
(def ^:private assert-dispatcher-capability!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'assert-dispatcher-capability!))
(def ^:private revoke-dispatcher-capability!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'revoke-dispatcher-capability!))
(def ^:private coordinator-manualize-late-command!
  (ns-resolve 'ca.jhuo.cordure.coordinator 'manualize-late-command!))

(defn- boundary-capability [dispatcher]
  (let [capability
        (or (locking dispatcher-capabilities
              (.get dispatcher-capabilities dispatcher))
            (throw (ex-info "Dispatcher has no trusted boundary capability"
                            {:error/type :dispatcher/capability-missing})))]
    ;; Capability presence and the Coordinator's current writer epoch are one
    ;; effect-entry check.  Every Adapter-capable public API calls this before
    ;; it reads host registries or invokes reconcile!/execute!/recover!.
    (assert-dispatcher-capability! (:coordinator dispatcher) capability)))

(defn dispatcher
  "Constructs an untrusted Dispatcher value. It cannot invoke an Adapter or
   record a Receipt. The four-argument deployment form additionally requires
   the runtime bootstrap secret and binds the fixed Adapter registry to the
   current Coordinator epoch."
  ([coordinator adapters policies]
   (->Dispatcher coordinator adapters policies))
  ([coordinator adapters policies bootstrap-secret]
   (let [writer-lock (:lock coordinator)]
     (locking writer-lock
       (let [result (->Dispatcher coordinator adapters policies)
             capability (issue-dispatcher-capability! coordinator bootstrap-secret)]
         (locking dispatcher-capabilities
           (.put dispatcher-capabilities result capability))
         result)))))

(defn close-dispatcher!
  "Idempotently revokes a trusted Dispatcher and removes both identity-table
   entries. Closed Dispatchers cannot perform or record effects."
  [dispatcher]
  ;; Use the same effect lock as dispatch/reconcile.  Once close returns, a
  ;; previously admitted Adapter call and its Receipt have either completed,
  ;; or the capability was revoked before either could begin.
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (when-let [capability (locking dispatcher-capabilities
                              (.remove dispatcher-capabilities dispatcher))]
        (revoke-dispatcher-capability! (:coordinator dispatcher) capability))))
  nil)

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- close-coordinator-dispatchers! [coordinator]
  (locking dispatcher-capabilities
    (let [iterator (.iterator (.entrySet dispatcher-capabilities))]
      (while (.hasNext iterator)
        (let [entry (.next iterator)]
          (when (identical? coordinator
                            (:coordinator (.getKey entry)))
            (.remove iterator))))))
  nil)

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- dispatcher-capability-count []
  (locking dispatcher-capabilities (.size dispatcher-capabilities)))

(defn assert-effect-authority!
  "Checks the non-copyable Dispatcher/Coordinator authority before a Lifecycle
   or Recovery workflow may plan or invoke any Adapter effect."
  [dispatcher]
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (boundary-capability dispatcher)
      dispatcher)))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- manualize-late-command!
  [dispatcher command-id reason evidence request-key]
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (coordinator-manualize-late-command!
       (:coordinator dispatcher) (boundary-capability dispatcher)
       command-id reason evidence request-key))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- open-recovery-session!
  "Issues an invocation-local, non-EDN authority used only by the Recovery
   executor. Holding a general Dispatcher is deliberately insufficient to
   drive Recovery control commands or effects."
  [dispatcher recovery-id]
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (boundary-capability dispatcher)
      (let [session (Object.)]
        (locking recovery-sessions
          (.put recovery-sessions session
                {:dispatcher dispatcher :recovery/id recovery-id}))
        session))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- close-recovery-session! [session]
  (locking recovery-sessions (.remove recovery-sessions session))
  nil)

(defn- assert-recovery-session! [dispatcher session recovery-id]
  (let [authority (locking recovery-sessions (.get recovery-sessions session))]
    (when-not (and authority
                   (identical? dispatcher (:dispatcher authority))
                   (= recovery-id (:recovery/id authority)))
      (throw (ex-info "Recovery execution requires an internal session authority"
                      {:error/type :recovery/session-required
                       :recovery/id recovery-id})))
    session))

(defn submit-recovery-command!
  "Trusted Recovery control ingress. Reservation, result and completion share
   the same non-copyable Dispatcher authority and writer lock as recover-token!."
  ([_dispatcher command _request-key]
   (throw (ex-info "Recovery control ingress is internal to the executor"
                   {:error/type :recovery/session-required
                    :recovery/id (:recovery/id command)})))
  ([dispatcher session command request-key]
   (let [writer-lock (get-in dispatcher [:coordinator :lock])
         recovery-id (or (:recovery/id command)
                         (get-in command [:recovery :recovery/id]))]
     (locking writer-lock
       (assert-recovery-session! dispatcher session recovery-id)
       (coordinator-submit-recovery-command!
        (:coordinator dispatcher) (boundary-capability dispatcher)
        command request-key)))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- submit-recovery-admission!
  "Narrow Lifecycle ingress for atomically admitting or resuming an abort.
   It cannot submit Recovery step/result/complete commands."
  [dispatcher command request-key]
  (when-not (and (= :transition/change-status (:command/type command))
                 (= :aborting (:status command)))
    (throw (ex-info "Expected an abort Recovery admission command"
                    {:error/type :recovery/admission-command})))
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (coordinator-submit-recovery-command!
       (:coordinator dispatcher) (boundary-capability dispatcher)
       command request-key))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- submit-process-stop-admission!
  "Narrow Lifecycle ingress that atomically binds an external Process stop to
   its Recovery preimage."
  [dispatcher command request-key]
  (when-not (and (= :process/change-status (:command/type command))
                 (= :stopping (:status command))
                 (or (:recovery command) (:recovery/completed-id command)))
    (throw (ex-info "Expected an external Process stop admission command"
                    {:error/type :process/stop-admission-command})))
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (coordinator-submit-recovery-command!
       (:coordinator dispatcher) (boundary-capability dispatcher)
       command request-key))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- submit-late-recovery-admission!
  "Narrow Application ingress that consumes one completed Command's late-result
   cleanup authority by durably binding its Recovery id."
  [dispatcher recovery request-key]
  (let [parent (:parent recovery)]
    (when-not (= :late-command (:parent/type parent))
      (throw (ex-info "Expected a late Command Recovery parent"
                      {:error/type :recovery/late-admission-command})))
    (let [writer-lock (get-in dispatcher [:coordinator :lock])]
      (locking writer-lock
        (coordinator-submit-recovery-command!
         (:coordinator dispatcher) (boundary-capability dispatcher)
         {:command/type :recovery/plan
          :recovery recovery
          :parent/admission {:command/id (:parent/id parent)
                             :run/id (:run/id parent)}}
         request-key)))))

(defn recover-token!
  "Recovery Adapter effect ingress. The caller supplies only durable identity;
   token authority is reloaded from State and must have the matching active
   reservation before the Adapter registry is consulted."
  ([_dispatcher recovery-id token-id _attempt]
   (throw (ex-info "Recovery effect ingress is internal to the executor"
                   {:error/type :recovery/session-required
                    :recovery/id recovery-id :token/id token-id})))
  ([dispatcher session recovery-id token-id attempt]
   (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (assert-recovery-session! dispatcher session recovery-id)
      (boundary-capability dispatcher)
      (let [state (coordinator/read-kernel-state (:coordinator dispatcher))
            recovery (get-in state [:recoveries recovery-id])
            token (get-in recovery [:recovery/tokens token-id])
            reservation (get-in recovery [:step-reservations token-id])]
        (when-not (and recovery token reservation
                       (= recovery-id (:recovery/id reservation))
                       (= token-id (:token/id reservation))
                       (= attempt (:attempt reservation))
                       (= :reserved (:status reservation))
                       (not (contains? (:step-results recovery) token-id))
                       (= :in-progress (:status recovery)))
          (throw (ex-info "Recovery effect lacks an active durable reservation"
                          {:error/type :recovery/reservation-required
                           :recovery/id recovery-id :token/id token-id
                           :attempt attempt})))
        (kernel/assert-recovery-current-authority! state recovery token-id)
        (let [boundary (get (:adapters dispatcher) (:adapter token))]
        (when-not boundary
          (throw (ex-info "Recovery adapter is unavailable"
                          {:error/type :recovery/missing-adapter
                           :adapter (:adapter token)})))
          (adapter/assert-recovery-result!
           token (adapter/recover! boundary token)
           :recovery-adapter-result)))))))

(declare record-receipt! dispatch-intent!)

(defn inspect-external!
  "Inspects a tracked Kernel entity. Adapter, domain and external reference are
   reloaded inside the writer fence and can never be supplied by the caller."
  ([_dispatcher adapter-id domain _external-ref]
   (throw (ex-info "Raw external inspection authority is forbidden"
                   {:error/type :inspection/entity-required
                    :adapter adapter-id :domain domain})))
  ([dispatcher entity-kind entity-id]
   (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
      (boundary-capability dispatcher)
      ;; Reject exact host representations before any State map lookup/hash.
      (canonical/assert-strict-edn! entity-kind :inspection/entity-kind)
      (canonical/assert-strict-edn! entity-id :inspection/entity-id)
      (let [state (coordinator/read-kernel-state (:coordinator dispatcher))
            request-key
            (str "inspection-plan:"
                 (canonical/content-id :inspection-subject
                                       [entity-kind entity-id
                                        (:journal/offset state)]))
            {:keys [intent/id]}
            (plan-boundary-inspection!
             (:coordinator dispatcher) (boundary-capability dispatcher)
             entity-kind entity-id request-key)
            _ (checkpoint/reached! :inspection/planned
                                   {:intent/id id :entity/kind entity-kind
                                    :entity/id entity-id})
            receipt (dispatch-intent! dispatcher id)]
        (if (= :succeeded (:status receipt))
          (let [result (:result receipt)]
            (when (and (= :process entity-kind)
                       (= :absent (:inspection/status result)))
              (orphan-inspected-process!
               (:coordinator dispatcher) (boundary-capability dispatcher)
               entity-id (:receipt/id receipt)
               (str "inspection-orphan:" (:receipt/id receipt))))
            result)
          (throw (ex-info "Inspection failed at the Adapter boundary"
                          {:error/type :inspection/failed
                           :intent/id id}))))))))

(defn- record-receipt!
  [dispatcher receipt request-key]
  (record-boundary-receipt! (:coordinator dispatcher)
                            (boundary-capability dispatcher)
                            receipt request-key))

(defn deliver-module-signal!
  "Delivers strict EDN from a trusted boundary to one authority-bound Module."
  [dispatcher instance-id signal-type subject payload request-key]
  (submit-module-signal!
   (:coordinator dispatcher) (boundary-capability dispatcher)
   {:command/type :module/signal
    :module/instance-id instance-id
    :signal/type signal-type
    :signal/subject subject
    :signal/payload payload}
   request-key))

(defn- intent-context [dispatcher intent-id]
  (let [state (coordinator/read-kernel-state (:coordinator dispatcher))
        intent (get-in state [:intents intent-id])
        grant (get-in state [:grants (:grant/id intent)])
        boundary (get (:adapters dispatcher) (:adapter intent))
        policy (get (:policies dispatcher) [(:adapter intent) (:operation intent)])]
    (when-not intent
      (throw (ex-info "No durable Intent exists" {:error/type :dispatcher/no-intent})))
    {:state state :intent intent :grant grant :adapter boundary :policy policy}))

(defn- recorded-receipt [state intent-id]
  (some (fn [[_ receipt]]
          (when (= intent-id (:intent/id receipt)) receipt))
        (:receipts state)))

(defn- assert-adapter-contract-before-effect!
  [state intent]
  (when (= :process/start (:operation intent))
    (let [artifact (get-in state
                           [:builds
                            (get-in state [:generations (:generation/id intent)
                                           :build/id])
                            :catalog-runtime])]
      (when-not artifact
        (throw (ex-info "Process Intent has no trusted Runtime Artifact"
                        {:error/type :catalog/runtime-artifact-missing
                         :intent/id (:intent/id intent)})))
      (catalog-runtime/adapter-contract artifact (:adapter intent)
                                        (:operation intent) :release)))
  true)

(defn- audit-rejection! [dispatcher intent _error]
  (coordinator/submit-command!
   (:coordinator dispatcher)
   {:command/type :audit/record
    :record {:audit/type :intent/rejected :intent/id (:intent/id intent)
             :operation (:operation intent)
             :error (evidence/exception-evidence :adapter/authorization)}}
   (str "intent-rejected:" (:intent/id intent) ":adapter-exception")))

(defn- durable-dispatch-failure!
  [dispatcher intent reason evidence]
  (let [runtime (:coordinator dispatcher)
        command (if-let [generation-id (:generation-release/id intent)]
                  {:command/type :generation/release-block
                   :generation/id generation-id :intent/id (:intent/id intent)
                   :reason reason :evidence evidence}
                  {:command/type :intent/manual :intent/id (:intent/id intent)
                   :reason reason :evidence evidence
                   :allowed-actions #{:retry :abandon}})
        request-key
        (str "dispatch-failure:" (:intent/id intent) ":" (name reason))]
    (if (:generation-release/id intent)
      (record-release-dispatch-failure!
       runtime (boundary-capability dispatcher) command request-key)
      (coordinator/submit-command! runtime command request-key))))

(defn- invalid-adapter-result!
  [dispatcher intent context]
  (durable-dispatch-failure!
   dispatcher intent :invalid-adapter-result
   {:error/type :adapter/result-grammar :context context})
  (throw (ex-info "Adapter returned a value outside its closed result grammar"
                  {:error/type :dispatcher/invalid-adapter-result
                   :intent/id (:intent/id intent) :context context})))

(defn- assert-effect-entry!
  "One pre-effect status/authority fence shared by dispatch, reconcile and all
   special workflow replay paths."
  ([state intent grant]
   (assert-effect-entry! state intent grant #{:pending :dispatched}))
  ([state intent grant allowed-statuses]
   (canonical/assert-strict-edn! (:operation intent) :intent/operation)
   (when-not (contains? allowed-statuses (:status intent))
     (throw (ex-info "Terminal Intent cannot enter an Adapter"
                     {:error/type :dispatcher/intent-terminal
                      :intent/id (:intent/id intent) :status (:status intent)})))
   (let [errors (if (contains? kernel/special-intent-kinds (:intent/kind intent))
                  (kernel/special-intent-authority-errors state intent)
                  (kernel/intent-authority-errors state intent grant))]
     (when (seq errors)
       (throw (ex-info "Intent failed the shared effect-entry authority gate"
                       {:error/type :dispatcher/effect-authority-invalid
                        :intent/id (:intent/id intent) :errors (vec errors)}))))
   intent))

(defn- release-receipt [intent status result error]
  (let [semantic {:intent/id (:intent/id intent)
                  :operation/id (:operation/id intent)
                  :status status
                  :result result
                  :error error}]
    (canonical/with-content-id :receipt :receipt/id semantic)))

(defn- execute-inspection! [dispatcher intent boundary]
  (when (= :pending (:status intent))
    (coordinator/submit-command! (:coordinator dispatcher)
                                 {:command/type :intent/dispatch
                                  :intent/id (:intent/id intent)}
                                 (str "inspection-dispatch:" (:intent/id intent)))
    (checkpoint/reached! :intent/dispatched {:intent/id (:intent/id intent)}))
  (let [domain (:domain intent)
        external-ref (get-in intent [:payload :external-ref])
        outcome
        (try
          {:result (if (satisfies? adapter/AdapterDomainContract boundary)
                     (adapter/inspect! boundary
                                       {:domain domain :external-ref external-ref})
                     (adapter/inspect! boundary external-ref))}
          (catch Throwable _
            {:error (evidence/exception-evidence :adapter/inspect)}))]
    (if-let [error (:error outcome)]
      (let [receipt (release-receipt intent :failed nil error)]
        (record-receipt! dispatcher receipt
                         (str "inspection-receipt:" (:receipt/id receipt)))
        receipt)
      (let [result (:result outcome)
            result (try (adapter/assert-inspection-result! external-ref result)
                        (catch clojure.lang.ExceptionInfo _
                          (invalid-adapter-result! dispatcher intent
                                                   :adapter-inspection-result)))
            result
            (if (and (= :present (:inspection/status result))
                     (= :process (get-in intent [:payload :entity/kind])))
              (let [state (coordinator/read-kernel-state
                           (:coordinator dispatcher))
                    source-receipt
                    (get-in state [:receipts
                                   (get-in intent [:payload :source/receipt-id])])
                    expected (get-in source-receipt
                                     [:result :process/identity])
                    observation (:observation result)
                    value (:value observation)]
                (when-not (and (map? value)
                               (= #{:external-ref :pid :alive?
                                    :process/identity}
                                  (set (keys value)))
                               (= external-ref (:external-ref value))
                               (true? (:alive? value))
                               (= expected (:process/identity value))
                               (= (:pid expected) (:pid value)))
                  (invalid-adapter-result! dispatcher intent
                                           :process-inspection-observation))
                result)
              result)
            inspection-status (:inspection/status result)
            succeeded? (contains? #{:present :absent} inspection-status)
            receipt (release-receipt intent (if succeeded? :succeeded :failed)
                                     result (when-not succeeded? result))]
        (record-receipt! dispatcher receipt
                         (str "inspection-receipt:" (:receipt/id receipt)))
        receipt))))

(defn- pin-recovery-runtime [dispatcher intent receipt]
  (if-let [token (:recovery-token receipt)]
    (let [state (coordinator/read-kernel-state (:coordinator dispatcher))
          runtime-id (get-in state
                             [:builds
                              (get-in state [:generations (:generation/id intent)
                                             :build/id])
                              :catalog-runtime :catalog-runtime/id])]
      (when-not runtime-id
        (throw (ex-info "Intent has no pinned Catalog Runtime Artifact"
                        {:error/type :recovery/runtime-artifact-missing
                         :intent/id (:intent/id intent)})))
      (when (and (:catalog-runtime/id token)
                 (not= runtime-id (:catalog-runtime/id token)))
        (throw (ex-info "Adapter returned a Recovery Token for another Runtime Artifact"
                        {:error/type :recovery/runtime-artifact-mismatch
                         :expected runtime-id
                         :actual (:catalog-runtime/id token)})))
      (canonical/with-content-id
       :receipt :receipt/id
       (-> receipt
           (dissoc :receipt/id)
           (assoc :recovery-token
                  (assoc token :catalog-runtime/id runtime-id)))))
    receipt))

(defn- assert-receipt-admissible!
  "Runs the pure Kernel admission before the post-effect durability boundary.
   Semantic failures are therefore distinguishable from a later Journal
   crash/outage, which must remain reconcilable under the same idempotency key."
  [dispatcher receipt]
  (kernel/decide
   (coordinator/read-kernel-state (:coordinator dispatcher))
   {:command/type :receipt/record :receipt receipt
    :receipt/trusted-boundary? true}
   (:module/runtime-context (:coordinator dispatcher)))
  receipt)

(defn- execute-release! [dispatcher intent boundary]
  ;; recover! is required to be idempotent. Repeating it closes the crash window
  ;; where the external release completed before its Receipt became durable.
  (when (= :pending (:status intent))
    (coordinator/submit-command! (:coordinator dispatcher)
                                 {:command/type :intent/dispatch
                                  :intent/id (:intent/id intent)}
                                 (str "dispatch:" (:intent/id intent)))
    (checkpoint/reached! :intent/dispatched {:intent/id (:intent/id intent)}))
  (checkpoint/reached! :adapter/recovery-invoking
                       {:intent/id (:intent/id intent)})
  (let [outcome (try
                  {:result (adapter/recover!
                            boundary (get-in intent [:payload :recovery-token]))}
                  (catch Throwable _
                    {:error (evidence/exception-evidence :adapter/recover)}))]
    (if-let [error (:error outcome)]
      (let [receipt (release-receipt intent :failed nil error)]
        (record-receipt! dispatcher receipt
                         (str "receipt:" (:receipt/id receipt)))
        receipt)
      (let [result (:result outcome)]
        ;; Validation is deliberately outside the Adapter exception channel so
        ;; a hostile ex-data value can never be mistaken for Kernel evidence.
        (try (adapter/assert-recovery-result!
              (get-in intent [:payload :recovery-token]) result
              :lease-release-result)
             (catch clojure.lang.ExceptionInfo _
               (invalid-adapter-result! dispatcher intent :lease-release-result)))
        (checkpoint/reached! :adapter/recovery-returned
                             {:intent/id (:intent/id intent) :result result})
        (let [succeeded? (contains? #{:recovered :already-recovered}
                                    (:recovery/status result))
              receipt (release-receipt intent
                                       (if succeeded? :succeeded :failed)
                                       result (when-not succeeded? result))]
          (record-receipt! dispatcher receipt
                           (str "receipt:" (:receipt/id receipt)))
          (checkpoint/reached! :receipt/recorded
                               {:intent/id (:intent/id intent)
                                :receipt/id (:receipt/id receipt)})
          receipt)))))

(defn- record-reconciled! [dispatcher intent receipt]
  (let [receipt (try
                  (->> receipt
                       (pin-recovery-runtime dispatcher intent)
                       (assert-receipt-admissible! dispatcher))
                  (catch clojure.lang.ExceptionInfo _
                    (invalid-adapter-result! dispatcher intent
                                             :adapter-reconcile-receipt)))]
    (record-receipt!
     dispatcher receipt
     (str "reconciled-receipt:" (:receipt/id receipt)))
  (checkpoint/reached! :receipt/recorded {:intent/id (:intent/id intent)
                                          :receipt/id (:receipt/id receipt)})
    receipt))

(defn- execute-and-record! [dispatcher intent boundary]
  (checkpoint/reached! :adapter/invoking {:intent/id (:intent/id intent)})
  (let [outcome (try
                  {:result (adapter/execute! boundary intent)}
                  (catch Throwable _
                    {:error (evidence/exception-evidence :adapter/execute)}))]
    (when-let [error (:error outcome)]
      (durable-dispatch-failure! dispatcher intent :adapter-exception error)
      (throw (ex-info "Adapter execute failed with closed evidence"
                      {:error/type :dispatcher/adapter-exception
                       :intent/id (:intent/id intent)})))
    (let [raw (:result outcome)
          receipt
          (try
            (adapter/assert-execute-result! intent raw :adapter-execute-result)
            (->> raw
                 (pin-recovery-runtime dispatcher intent)
                 (assert-receipt-admissible! dispatcher))
            (catch clojure.lang.ExceptionInfo _
              (invalid-adapter-result! dispatcher intent :adapter-execute-result)))]
      (checkpoint/reached! :adapter/returned {:intent/id (:intent/id intent)
                                              :receipt/id (:receipt/id receipt)})
      (record-receipt! dispatcher receipt
                       (str "receipt:" (:receipt/id receipt)))
      (checkpoint/reached! :receipt/recorded
                           {:intent/id (:intent/id intent)
                            :receipt/id (:receipt/id receipt)})
      receipt)))

(defn- reconcile-dispatched! [dispatcher intent boundary retry-not-executed?]
  (let [outcome (try
                  {:result (adapter/reconcile! boundary intent)}
                  (catch Throwable _
                    {:error (evidence/exception-evidence :adapter/reconcile)}))
        _ (when-let [error (:error outcome)]
            (durable-dispatch-failure! dispatcher intent :adapter-exception error)
            (throw (ex-info "Adapter reconcile failed with closed evidence"
                            {:error/type :dispatcher/adapter-exception
                             :intent/id (:intent/id intent)})))
        raw (:result outcome)
        {:keys [reconciliation/status receipt evidence]}
        (try (adapter/assert-reconciliation-result! intent raw)
             (catch clojure.lang.ExceptionInfo _
               (invalid-adapter-result! dispatcher intent
                                        :adapter-reconcile-result)))]
    (case status
      :applied (record-reconciled! dispatcher intent receipt)
      :not-executed (if retry-not-executed?
                      (execute-and-record! dispatcher intent boundary)
                      {:status :not-executed :intent/id (:intent/id intent)})
      :unknown {:status :unknown :intent/id (:intent/id intent)}
      :conflict {:status :conflict :intent/id (:intent/id intent)
                 :evidence evidence})))

(defn dispatch-intent! [dispatcher intent-id]
  ;; The Journal writer lock is also the effect-executor fence. close/restart
  ;; waits for this critical section; after it returns no stale object can
  ;; reach context lookup, reconciliation, execution, or Receipt admission.
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
    (boundary-capability dispatcher)
    (let [{:keys [state intent grant adapter policy]} (intent-context dispatcher intent-id)
          fence (get-in state [:generations (:generation/id intent) :fence])
          existing (recorded-receipt state intent-id)
          _ (when-not existing
              (assert-adapter-contract-before-effect! state intent))]
      (cond
      existing existing

      (nil? adapter)
      (if (:generation-release/id intent)
        (durable-dispatch-failure!
         dispatcher intent :missing-adapter {:adapter (:adapter intent)})
        (throw (ex-info "Intent adapter is unavailable"
                        {:error/type :dispatcher/no-adapter
                         :adapter (:adapter intent)})))

      (= :entity/inspect (:intent/kind (assert-effect-entry! state intent grant)))
      (execute-inspection! dispatcher intent adapter)

      (= :lease/release (:intent/kind (assert-effect-entry! state intent grant)))
      (execute-release! dispatcher intent adapter)

      (= :dispatched (:status intent))
      (let [_ (assert-effect-entry! state intent grant)
            result (reconcile-dispatched! dispatcher intent adapter true)]
        (if (:receipt/id result)
          result
          (throw (ex-info "Dispatched intent requires manual reconciliation"
                          {:error/type :dispatcher/manual-reconciliation
                           :intent/id intent-id
                           :reconciliation/status (:status result)
                           :evidence (:evidence result)}))))

      :else
      (let [_ (assert-effect-entry! state intent grant)
            authorization (try
                            (adapter/authorize-intent! state intent grant policy fence)
                            (catch clojure.lang.ExceptionInfo error
                              (audit-rejection! dispatcher intent error)
                              (throw error)))]
        (if (= :candidate-sink authorization)
          (let [receipt (canonical/with-content-id
                         :receipt :receipt/id
                         {:intent/id intent-id
                          :operation/id (:operation/id intent)
                          :status :succeeded
                          :result {:effect/status :simulated
                                   :domain :candidate}})]
            (record-reconciled! dispatcher intent receipt)
            (assoc receipt :effect/status :simulated))
          (do
            (coordinator/submit-command! (:coordinator dispatcher)
                                         {:command/type :intent/dispatch
                                          :intent/id intent-id}
                                         (str "dispatch:" intent-id))
            (checkpoint/reached! :intent/dispatched {:intent/id intent-id})
            (execute-and-record! dispatcher intent adapter)))))))))

(defn reconcile-intent! [dispatcher intent-id]
  (let [writer-lock (get-in dispatcher [:coordinator :lock])]
    (locking writer-lock
    ;; This must precede even intent-context: adapters and host policy are part
    ;; of the protected effect surface, not merely Receipt persistence.
    (boundary-capability dispatcher)
    (let [{:keys [state intent grant adapter]} (intent-context dispatcher intent-id)
          manual-outbox-query?
          (and (= :manual-reconciliation (:status intent))
               (= :outbox/commit (:intent/kind intent))
               (some (fn [[_ item]]
                       (and (= (:intent/id intent) (:intent/id item))
                            (contains? #{:committing :manual-reconciliation}
                                       (:status item))))
                     (:outbox state)))
          allowed-statuses (cond-> #{:pending :dispatched}
                             manual-outbox-query?
                             (conj :manual-reconciliation))]
      (if-let [existing (recorded-receipt state intent-id)]
        existing
        (do
          (assert-effect-entry! state intent grant allowed-statuses)
          (cond
          (nil? adapter) (dispatch-intent! dispatcher intent-id)
          (contains? #{:lease/release :entity/inspect} (:intent/kind intent))
          (dispatch-intent! dispatcher intent-id)
          :else (reconcile-dispatched! dispatcher intent adapter true))))))))

(defn pending-intents [dispatcher]
  (->> (:intents (coordinator/read-kernel-state (:coordinator dispatcher)))
       vals
       (filter #(contains? #{:pending :dispatched} (:status %)))
       (sort-by (comp pr-str :intent/id))))
