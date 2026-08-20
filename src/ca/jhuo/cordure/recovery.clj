(ns ca.jhuo.cordure.recovery
  "Deterministic Recovery Graph planning and durable adapter execution."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.evidence :as evidence]
            [ca.jhuo.cordure.journal :as journal]))

(defrecord RecoveryHandlerRegistry [catalog-id catalog-runtime-id handlers])

(def ^:private open-recovery-session!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'open-recovery-session!))
(def ^:private close-recovery-session!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'close-recovery-session!))

(def built-in-recovery-handlers
  #{:mock/release :workspace/restore-root :process/terminate
    :database/drop-branch :database-file/restore-value})

(defn handler-registry [catalog-or-runtime handlers]
  (when-not (map? catalog-or-runtime)
    (throw (ex-info "Recovery registry requires a verified runtime artifact"
                    {:error/type :recovery/runtime-artifact-required})))
  (let [artifact (catalog-runtime/assert-runtime-artifact!
                  catalog-or-runtime)]
    (->RecoveryHandlerRegistry (:catalog/id artifact)
                               (:catalog-runtime/id artifact) handlers)))

(defn recovery-handler-key [token]
  (if (map? (:handler token))
    (select-keys (:handler token) [:catalog/id :symbol :version])
    {:catalog/id (:catalog/id token)
     :symbol (:handler token)
     :version (:handler/version token)}))

(defn validate-recovery-handler!
  "Pins custom Recovery interpretation to an allow-listed Catalog/symbol/version."
  [registry token]
  (if registry
    (let [handler-key (recovery-handler-key token)]
      (when-not (= (:catalog-id registry) (:catalog/id handler-key))
        (throw (ex-info "Recovery token Catalog is not pinned to this registry"
                        {:error/type :recovery/catalog-mismatch
                         :handler handler-key})))
      (when-not (= (:catalog-runtime-id registry)
                   (:catalog-runtime/id token))
        (throw (ex-info "Recovery token Runtime Artifact is not pinned"
                        {:error/type :recovery/runtime-artifact-mismatch
                         :expected (:catalog-runtime-id registry)
                         :actual (:catalog-runtime/id token)})))
      (when-not (contains? (:handlers registry) handler-key)
        (throw (ex-info "Recovery handler version is not registered"
                        {:error/type :recovery/handler-version
                         :handler handler-key}))))
    (when-not (contains? built-in-recovery-handlers (:handler token))
      (throw (ex-info "Custom Recovery handler requires a Catalog registry"
                      {:error/type :recovery/registry-required
                       :handler (:handler token)
                       :catalog/id (:catalog/id token)}))))
  token)

(defn recovery-order
  "Returns recovery order. graph maps node -> nodes that must recover after node,
   matching the architecture's `callback -> connection -> process` convention."
  [graph]
  (let [nodes (set (concat (keys graph) (mapcat seq (vals graph))))
        incoming (reduce-kv
                  (fn [m from tos]
                    (reduce #(update %1 %2 (fnil conj #{}) from) m tos))
                  (zipmap nodes (repeat #{})) graph)]
    (loop [remaining nodes incoming incoming order []]
      (if (empty? remaining)
        order
        (let [ready (sort-by pr-str (filter #(empty? (get incoming %)) remaining))]
          (when (empty? ready)
            (throw (ex-info "Recovery graph contains a cycle"
                            {:error/type :recovery/cycle :remaining remaining})))
          (let [node (first ready)]
            (recur (disj remaining node)
                   (reduce #(update %1 %2 disj node) incoming (get graph node #{}))
                   (conj order node))))))))

(defn- recovery-record [runtime recovery-id]
  (get-in (coordinator/read-kernel-state runtime) [:recoveries recovery-id]))

(defn- record-step-failure!
  [intent-dispatcher session recovery-id token-id attempt _error]
  (dispatcher/submit-recovery-command!
   intent-dispatcher session
   {:command/type :recovery/step-result
    :recovery/id recovery-id :token/id token-id
    :status :failed
    :error (evidence/exception-evidence :recovery/adapter)
    :attempt attempt}
   (str "recovery-step:" recovery-id ":" token-id ":" attempt)))

(def ^:private terminal-recovery-error-types
  #{:recovery/missing-token :recovery/missing-adapter
    :recovery/registry-required :recovery/catalog-mismatch
    :recovery/runtime-artifact-mismatch :recovery/handler-version
    :kernel/raw-handle :kernel/non-strict-edn :adapter/result-grammar
    :recovery/non-success-result})

(defn- record-terminal-manual!
  [intent-dispatcher session recovery-id token-id attempt error-type]
  (dispatcher/submit-recovery-command!
   intent-dispatcher session
   {:command/type :recovery/manual
    :recovery/id recovery-id
    :reason error-type
    :evidence {:token/id token-id :attempt attempt
               :error (evidence/exception-evidence :recovery/preimage)}}
   (str "recovery-manual:" recovery-id ":" token-id ":" attempt)))

(defn execute-recovery!
  "Executes a durable Recovery only through a trusted Dispatcher. The admitted
   token preimages are persisted by :recovery/plan and are the sole authority
   on retries/restart; tokens-by-id is consulted only while creating that plan."
  ([runtime intent-dispatcher recovery tokens-by-id]
   (execute-recovery! runtime intent-dispatcher recovery tokens-by-id nil))
  ([runtime intent-dispatcher recovery tokens-by-id registry]
   (when-not (identical? runtime (:coordinator intent-dispatcher))
     (throw (ex-info "Recovery Dispatcher belongs to another Coordinator"
                     {:error/type :recovery/dispatcher-runtime-mismatch})))
   ;; This check precedes planning, registry interpretation and every possible
   ;; Adapter lookup/effect. Copied, closed and stale objects fail here.
   (dispatcher/assert-effect-authority! intent-dispatcher)
   (let [recovery-id (:recovery/id recovery)
         writer-lock (:lock runtime)
         session (open-recovery-session! intent-dispatcher recovery-id)]
     (try
      (when-not (recovery-record runtime recovery-id)
       (dispatcher/submit-recovery-command!
        intent-dispatcher session
        {:command/type :recovery/plan
         :recovery (assoc recovery :recovery/tokens tokens-by-id)}
        (str "plan-recovery:" recovery-id))
       (checkpoint/reached! :recovery/planned {:recovery/id recovery-id}))
     (let [persisted (recovery-record runtime recovery-id)
           graph (:recovery/graph persisted)
           order (recovery-order graph)]
       (when (= :manual-reconciliation (:status persisted))
         (throw (ex-info "Recovery requires durable Manual reconciliation"
                         {:error/type :recovery/manual
                          :recovery/id recovery-id
                          :manual (:manual persisted)})))
       (doseq [token-id order]
         ;; One writer fence covers reserve -> validation -> Adapter -> result.
         ;; Concurrent Recovery workers therefore cannot dispatch the same
         ;; reservation simultaneously, while a crash reuses its stable key.
         (locking writer-lock
           (let [current (recovery-record runtime recovery-id)]
             (when-not (contains? (:step-results current) token-id)
               (let [reservation
                     (dispatcher/submit-recovery-command!
                      intent-dispatcher session
                      {:command/type :recovery/reserve-step
                       :recovery/id recovery-id :token/id token-id}
                      (str "reserve-recovery-step:" recovery-id ":" token-id ":"
                           (or (get-in current
                                       [:step-reservations token-id :attempt])
                               (inc (get-in current
                                            [:step-attempts token-id] 0)))))
                     attempt (:attempt reservation)
                     token (get-in (recovery-record runtime recovery-id)
                                   [:recovery/tokens token-id])]
                 #_{:clj-kondo/ignore [:redundant-let]}
                 (let [result
                       (try
                         (checkpoint/reached! :recovery/step-reserved
                                              {:recovery/id recovery-id
                                               :token/id token-id
                                               :attempt attempt})
                         (when-not token
                           (throw (ex-info "Durable Recovery token is unavailable"
                                           {:error/type :recovery/missing-token
                                            :token/id token-id})))
                         (validate-recovery-handler! registry token)
                         (checkpoint/reached! :recovery/step-invoking
                                              {:recovery/id recovery-id
                                               :token/id token-id
                                               :attempt attempt})
                         (let [result (dispatcher/recover-token!
                                       intent-dispatcher session recovery-id token-id
                                       attempt)]
                           (when-not (contains? #{:recovered :already-recovered}
                                                (:recovery/status result))
                             (throw
                              (ex-info
                               "Recovery Adapter did not recover its subject"
                               {:error/type :recovery/non-success-result
                                :status (:recovery/status result)})))
                           ;; Validate the returned value before it reaches a
                           ;; checkpoint hook or a Journal command. A host value
                           ;; is never retained in evidence.
                           (canonical/assert-strict-edn!
                            result :recovery-adapter-result)
                           (checkpoint/reached! :recovery/step-returned
                                                {:recovery/id recovery-id
                                                 :token/id token-id
                                                 :attempt attempt
                                                 :result result})
                           result)
                         (catch Throwable error
                           (let [error-type
                                 (when (= clojure.lang.ExceptionInfo (class error))
                                   (let [data (ex-data error)]
                                     (when (canonical/strict-edn-value? data)
                                       (:error/type data))))
                                 hostile-error? (instance? Error error)
                                 terminal-reason
                                 (if hostile-error?
                                   :recovery/hostile-throwable
                                   error-type)]
                           (if (or hostile-error?
                                   (contains? terminal-recovery-error-types
                                              error-type))
                             (record-terminal-manual!
                              intent-dispatcher session recovery-id token-id attempt
                              terminal-reason)
                             (record-step-failure!
                              intent-dispatcher session recovery-id token-id attempt error))
                           (throw error))))
                       request-key
                       (str "recovery-step:" recovery-id ":" token-id ":" attempt)
                       command {:command/type :recovery/step-result
                                :recovery/id recovery-id :token/id token-id
                                :status :succeeded :result result
                                :attempt attempt}]
                   (try
                     (dispatcher/submit-recovery-command!
                      intent-dispatcher session command request-key)
                     (checkpoint/reached! :recovery/step-recorded
                                          {:recovery/id recovery-id
                                           :token/id token-id
                                           :attempt attempt})
                     (catch Throwable publication-error
                       (let [current (recovery-record runtime recovery-id)
                             completion (get-in current
                                                [:step-completions token-id])
                             state-committed?
                             (and (contains? (:step-results current) token-id)
                                  (= attempt (:attempt completion)))
                             journal-committed?
                             (some? (journal/batch-by-request
                                     (:journal runtime) request-key))]
                         (cond
                           ;; :kernel/state-published and later hooks run after
                           ;; both Journal append and State publication. Their
                           ;; failure is notification-only and cannot rewrite a
                           ;; successful semantic commit as Manual.
                           state-committed? nil

                           ;; The Journal won but State publication did not.
                           ;; Leave the reservation/result for replay from the
                           ;; same request key in a restored Coordinator. Never
                           ;; emit a contradictory Manual event in this stale
                           ;; runtime and never invoke the Adapter again here.
                           journal-committed? (throw publication-error)

                           :else
                           (do
                             (record-terminal-manual!
                              intent-dispatcher session recovery-id token-id
                              attempt :recovery/result-publication-failed)
                             (throw publication-error))))))))))))
       (let [current (recovery-record runtime recovery-id)
             results (mapv (fn [token-id]
                             [token-id (get-in current
                                               [:step-results token-id])])
                           order)]
         (when-not (= :completed (:status current))
           (dispatcher/submit-recovery-command!
            intent-dispatcher session
            {:command/type :recovery/complete
             :recovery/id recovery-id :result results}
            (str "complete-recovery:" recovery-id))
           (checkpoint/reached! :recovery/completed {:recovery/id recovery-id}))
         results))
       (finally
         (close-recovery-session! session))))))
