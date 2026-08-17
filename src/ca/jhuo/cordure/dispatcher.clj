(ns ca.jhuo.cordure.dispatcher
  "Durable-before-effect Intent dispatcher and crash reconciliation."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]))

(defrecord Dispatcher [coordinator adapters policies])

(defn dispatcher [coordinator adapters policies]
  (->Dispatcher coordinator adapters policies))

(defn- intent-context [dispatcher intent-id]
  (let [state (coordinator/read-kernel-state (:coordinator dispatcher))
        intent (get-in state [:intents intent-id])
        grant (get-in state [:grants (:grant/id intent)])
        boundary (get (:adapters dispatcher) (:adapter intent))
        policy (get (:policies dispatcher) [(:adapter intent) (:operation intent)])]
    (when-not intent
      (throw (ex-info "No durable Intent exists" {:error/type :dispatcher/no-intent})))
    (when-not boundary
      (throw (ex-info "Intent adapter is unavailable"
                      {:error/type :dispatcher/no-adapter :adapter (:adapter intent)})))
    {:state state :intent intent :grant grant :adapter boundary :policy policy}))

(defn- recorded-receipt [state intent-id]
  (some (fn [[_ receipt]]
          (when (= intent-id (:intent/id receipt)) receipt))
        (:receipts state)))

(defn- audit-rejection! [dispatcher intent error]
  (coordinator/submit-command!
   (:coordinator dispatcher)
   {:command/type :audit/record
    :record {:audit/type :intent/rejected :intent/id (:intent/id intent)
             :operation (:operation intent)
             :error/type (:error/type (ex-data error))
             :message (.getMessage error)}}
   (str "intent-rejected:" (:intent/id intent) ":"
        (or (:error/type (ex-data error)) :unknown))))

(defn- release-receipt [intent status result error]
  (let [semantic {:intent/id (:intent/id intent)
                  :operation/id (:operation/id intent)
                  :status status
                  :result result
                  :error error}]
    (canonical/with-content-id :receipt :receipt/id semantic)))

(defn- execute-release! [dispatcher intent boundary]
  ;; recover! is required to be idempotent. Repeating it closes the crash window
  ;; where the external release completed before its Receipt became durable.
  (coordinator/submit-command! (:coordinator dispatcher)
                               {:command/type :intent/dispatch
                                :intent/id (:intent/id intent)}
                               (str "dispatch:" (:intent/id intent)))
  (checkpoint/reached! :intent/dispatched {:intent/id (:intent/id intent)})
  (let [receipt
        (try
          (let [_ (checkpoint/reached! :adapter/recovery-invoking
                                       {:intent/id (:intent/id intent)})
                result (adapter/recover! boundary
                                         (get-in intent [:payload :recovery-token]))
                _ (checkpoint/reached! :adapter/recovery-returned
                                       {:intent/id (:intent/id intent)
                                        :result result})
                succeeded? (not (contains? #{:failed :conflict :unknown}
                                            (:status result)))]
            (release-receipt intent (if succeeded? :succeeded :failed)
                             result (when-not succeeded? result)))
          (catch Exception error
            (release-receipt intent :failed nil
                             {:message (.getMessage error)
                              :error/type (or (:error/type (ex-data error))
                                              :lease/release-failed)})))]
    (coordinator/submit-command! (:coordinator dispatcher)
                                 {:command/type :receipt/record :receipt receipt}
                                 (str "receipt:" (:receipt/id receipt)))
    (checkpoint/reached! :receipt/recorded {:intent/id (:intent/id intent)
                                            :receipt/id (:receipt/id receipt)})
    receipt))

(defn- record-reconciled! [dispatcher intent receipt]
  (coordinator/submit-command! (:coordinator dispatcher)
                               {:command/type :receipt/record :receipt receipt}
                               (str "reconciled-receipt:" (:receipt/id receipt)))
  (checkpoint/reached! :receipt/recorded {:intent/id (:intent/id intent)
                                          :receipt/id (:receipt/id receipt)})
  receipt)

(defn- execute-and-record! [dispatcher intent boundary]
  (checkpoint/reached! :adapter/invoking {:intent/id (:intent/id intent)})
  (let [receipt (adapter/execute! boundary intent)]
    (checkpoint/reached! :adapter/returned {:intent/id (:intent/id intent)
                                            :receipt/id (:receipt/id receipt)})
    (coordinator/submit-command! (:coordinator dispatcher)
                                 {:command/type :receipt/record
                                  :receipt receipt}
                                 (str "receipt:" (:receipt/id receipt)))
    (checkpoint/reached! :receipt/recorded {:intent/id (:intent/id intent)
                                            :receipt/id (:receipt/id receipt)})
    receipt))

(defn- reconcile-dispatched! [dispatcher intent boundary retry-not-executed?]
  (let [{:keys [reconciliation/status receipt evidence]}
        (adapter/reconciliation-result (adapter/reconcile! boundary intent))]
    (case status
      :applied (record-reconciled! dispatcher intent receipt)
      :not-executed (if retry-not-executed?
                      (execute-and-record! dispatcher intent boundary)
                      {:status :not-executed :intent/id (:intent/id intent)})
      :unknown {:status :unknown :intent/id (:intent/id intent)}
      :conflict {:status :conflict :intent/id (:intent/id intent)
                 :evidence evidence})))

(defn dispatch-intent! [dispatcher intent-id]
  (let [{:keys [state intent grant adapter policy]} (intent-context dispatcher intent-id)
        fence (get-in state [:generations (:generation/id intent) :fence])
        existing (recorded-receipt state intent-id)]
    (cond
      existing existing

      (= :lease/release (:intent/kind intent))
      (execute-release! dispatcher intent adapter)

      (= :dispatched (:status intent))
      (let [result (reconcile-dispatched! dispatcher intent adapter true)]
        (if (:receipt/id result)
          result
          (throw (ex-info "Dispatched intent requires manual reconciliation"
                          {:error/type :dispatcher/manual-reconciliation
                           :intent/id intent-id
                           :reconciliation/status (:status result)
                           :evidence (:evidence result)}))))

      :else
      (let [authorization (try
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
            (execute-and-record! dispatcher intent adapter)))))))

(defn reconcile-intent! [dispatcher intent-id]
  (let [{:keys [state intent adapter]} (intent-context dispatcher intent-id)]
    (if-let [existing (recorded-receipt state intent-id)]
      existing
      (if (= :lease/release (:intent/kind intent))
        (execute-release! dispatcher intent adapter)
        (reconcile-dispatched! dispatcher intent adapter true)))))

(defn pending-intents [dispatcher]
  (->> (:intents (coordinator/read-kernel-state (:coordinator dispatcher)))
       vals
       (filter #(contains? #{:pending :dispatched} (:status %)))
       (sort-by (comp pr-str :intent/id))))
