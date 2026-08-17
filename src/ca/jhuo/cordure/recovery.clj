(ns ca.jhuo.cordure.recovery
  "Deterministic Recovery Graph planning and durable adapter execution."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]))

(defrecord RecoveryHandlerRegistry [catalog-id catalog-runtime-id handlers])

(def built-in-recovery-handlers
  #{:mock/release :workspace/restore-root :process/terminate
    :database/drop-branch :database-file/restore-value})

(defn handler-registry [catalog-or-runtime handlers]
  (if (map? catalog-or-runtime)
    (let [artifact (catalog-runtime/assert-runtime-artifact!
                    catalog-or-runtime)]
      (->RecoveryHandlerRegistry (:catalog/id artifact)
                                 (:catalog-runtime/id artifact) handlers))
    (->RecoveryHandlerRegistry catalog-or-runtime nil handlers)))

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

(defn execute-recovery!
  ([runtime adapters recovery tokens-by-id]
   (execute-recovery! runtime adapters recovery tokens-by-id nil))
  ([runtime adapters recovery tokens-by-id registry]
  (let [recovery-id (:recovery/id recovery)]
    (when-not (get-in (coordinator/read-kernel-state runtime)
                      [:recoveries recovery-id])
      (coordinator/submit-command! runtime
                                   {:command/type :recovery/plan :recovery recovery}
                                   (str "plan-recovery:" recovery-id))
      (checkpoint/reached! :recovery/planned {:recovery/id recovery-id}))
    (doseq [token-id (recovery-order (:recovery/graph recovery))
            :when (nil? (get-in (coordinator/read-kernel-state runtime)
                                [:recoveries recovery-id :step-results token-id]))]
      (let [token (get tokens-by-id token-id)
            boundary (get adapters (:adapter token))
            attempt (inc (get-in (coordinator/read-kernel-state runtime)
                                 [:recoveries recovery-id :step-attempts token-id] 0))]
        (when-not token
          (throw (ex-info "Recovery token is unavailable"
                          {:error/type :recovery/missing-token :token/id token-id})))
        (validate-recovery-handler! registry token)
        (when-not boundary
          (throw (ex-info "Recovery adapter is unavailable"
                          {:error/type :recovery/missing-adapter
                           :adapter (:adapter token)})))
        (try
          (let [_ (checkpoint/reached! :recovery/step-invoking
                                       {:recovery/id recovery-id
                                        :token/id token-id :attempt attempt})
                result (adapter/recover! boundary token)
                _ (checkpoint/reached! :recovery/step-returned
                                       {:recovery/id recovery-id
                                        :token/id token-id :attempt attempt
                                        :result result})]
            (coordinator/submit-command!
             runtime {:command/type :recovery/step-result
                      :recovery/id recovery-id :token/id token-id
                      :status :succeeded :result result :attempt attempt}
             (str "recovery-step:" recovery-id ":" token-id ":" attempt))
            (checkpoint/reached! :recovery/step-recorded
                                 {:recovery/id recovery-id
                                  :token/id token-id :attempt attempt}))
          (catch Exception error
            (coordinator/submit-command!
             runtime {:command/type :recovery/step-result
                      :recovery/id recovery-id :token/id token-id
                      :status :failed :error {:message (.getMessage error)}
                      :attempt attempt}
             (str "recovery-step:" recovery-id ":" token-id ":" attempt))
            (throw error)))))
    (let [results (mapv (fn [token-id]
                          [token-id
                           (get-in (coordinator/read-kernel-state runtime)
                                   [:recoveries recovery-id :step-results token-id])])
                        (recovery-order (:recovery/graph recovery)))]
      (coordinator/submit-command! runtime
                                   {:command/type :recovery/complete
                                   :recovery/id recovery-id :result results}
                                   (str "complete-recovery:" recovery-id))
      (checkpoint/reached! :recovery/completed {:recovery/id recovery-id})
      results))))
