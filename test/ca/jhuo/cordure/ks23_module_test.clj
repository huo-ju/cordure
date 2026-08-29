(ns ca.jhuo.cordure.ks23-module-test
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.ks23-support :as support]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.modules.deadline-quota :as deadline-quota]
            [ca.jhuo.cordure.modules.scheduler :as scheduler]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.supervisor :as supervisor]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is testing]])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- error-data [f]
  (ex-data (try (f) nil
                (catch clojure.lang.ExceptionInfo error error))))

(defn- scheduler-state [runtime instance-id]
  (get-in (support/instance-record runtime instance-id) [:module/state]))

(defn- quota-state [runtime instance-id]
  (get-in (support/instance-record runtime instance-id) [:module/state]))

(defn- schedule!
  ([runtime instance-id timer-id request-key]
   (schedule! runtime instance-id timer-id request-key nil))
  ([runtime instance-id timer-id request-key priority]
   (support/module-command!
    runtime instance-id :scheduler/schedule
    (cond-> {:timer/id timer-id :fire-at 50 :deadline 60
             :payload {:message :wake-up}}
      priority (assoc :priority priority))
    request-key)))

(defn- timer-dispatcher [runtime boundary]
  (dispatcher/dispatcher runtime {:timer boundary}
                         {[:timer :timer/register] :recoverable}
                         support/bootstrap-secret))

(defn- dispatch-registration!
  [runtime instance-id boundary]
  (let [intent (last (support/child-intents runtime instance-id))
        dispatch (timer-dispatcher runtime boundary)
        receipt (dispatcher/dispatch-intent! dispatch (:intent/id intent))]
    {:dispatcher dispatch :intent intent :receipt receipt}))

(defn- fire!
  [dispatch runtime instance-id timer-id receipt-id fired-at request-key]
  (dispatcher/deliver-module-signal!
   dispatch instance-id :scheduler/fired
   (support/signal-subject runtime instance-id)
   {:timer/id timer-id :receipt/id receipt-id :fired-at fired-at}
   request-key))

(defn- execute-receipt [intent]
  (canonical/with-content-id
   :receipt :receipt/id
   {:result/version adapter/adapter-result-version
    :result/type :execute
    :subject/id (adapter/intent-subject-id intent)
    :intent/id (:intent/id intent)
    :operation/id (:operation/id intent)
    :status :succeeded
    :external-ref (str "retry:" (:idempotency-key intent))
    :result (:payload intent)}))

(defrecord RetryBoundary [effects calls]
  adapter/BoundaryAdapter
  (execute! [_ intent]
    (swap! calls conj :execute)
    (or (get @effects (:idempotency-key intent))
        (let [receipt (execute-receipt intent)]
          (swap! effects assoc (:idempotency-key intent) receipt)
          receipt)))
  (reconcile! [_ intent]
    (swap! calls conj :reconcile)
    (if-let [receipt (get @effects (:idempotency-key intent))]
      (adapter/reconciliation-outcome intent :applied receipt)
      (adapter/reconciliation-outcome intent :not-executed
                                      {:proof :adapter-not-applied})))
  (recover! [_ token]
    (adapter/recovery-outcome token :recovered))
  (inspect! [_ external-ref]
    (adapter/inspection-outcome external-ref :absent)))

(defn- retry-boundary []
  (->RetryBoundary (atom {}) (atom [])))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.ks23-module-test/unknown-event-decide
        :cordure/registry-version 1}
  unknown-event-decide [_state _authority command]
  {:module/events
   [{:module/event-type :scheduler/unknown
     :module/payload {:event/kind :unknown}}]
   :kernel/requests []
   :reply {:timer/id (get-in command [:module/payload :timer/id])
           :status :waiting-registration}})

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.ks23-module-test/core-event-forgery-decide
        :cordure/registry-version 1}
  core-event-forgery-decide [_state _authority command]
  {:module/events
   [{:event/type :receipt/recorded
     :receipt {:receipt/id :forged}}]
   :kernel/requests []
   :reply {:timer/id (get-in command [:module/payload :timer/id])
           :status :waiting-registration}})

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.ks23-module-test/borrower-forgery-decide
        :cordure/registry-version 1}
  borrower-forgery-decide [_state _authority command]
  {:module/events []
   :kernel/requests
   [{:request/type :kernel/borrower-request
     :correlation/key :forged
     :payload {:lease-ids #{} :root-ids #{:forged-root}}}]
   :reply {:timer/id (get-in command [:module/payload :timer/id])
           :status :waiting-registration}})

(def projection-calls (atom 0))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.ks23-module-test/counting-invariants
        :cordure/registry-version 1}
  counting-invariants [state authority]
  (swap! projection-calls inc)
  (scheduler/invariants state authority))

(defn- descriptor [symbol]
  {:registry/key symbol :registry/version 1})

(defn- custom-environment [specs handler-vars]
  (let [registry
        (module-runtime/host-registry
         {:handlers handler-vars
          :schemas (merge scheduler/schema-vars deadline-quota/schema-vars)})
        host (module-runtime/inert-host registry specs)
        context (support/runtime-context host specs)
        catalog (support/module-catalog specs)
        log (journal/memory-journal)]
    (support/environment log catalog context)))

(deftest scheduler-effect-fired-cancel-late-and-duplicate-oracle
  (let [log (journal/memory-journal)
        {:keys [runtime] :as environment} (support/environment log)
        instance-id (support/install! environment scheduler/spec-v2
                                      :scheduler-v3 "ks23:scheduler-install")
        schedule-reply (schedule! runtime instance-id :timer-1
                                  "ks23:schedule-1" :normal)
        intents (support/child-intents runtime instance-id)
        intent (first intents)
        boundary (adapter/mock-adapter)
        {dispatch :dispatcher receipt :receipt}
        (dispatch-registration! runtime instance-id boundary)
        after-receipt (coordinator/read-kernel-state runtime)
        fire-reply (fire! dispatch runtime instance-id :timer-1
                          (:receipt/id receipt) 50 "ks23:fire-1")
        after-fire-offset (journal/last-offset log)
        duplicate-fire (fire! dispatch runtime instance-id :timer-1
                              (:receipt/id receipt) 50 "ks23:fire-1")
        after-duplicate-fire-offset (journal/last-offset log)
        late-cancel (support/module-command!
                     runtime instance-id :scheduler/cancel
                     {:timer/id :timer-1 :reason :caller-cancelled}
                     "ks23:cancel-after-fire")]
    (is (= {:timer/id :timer-1 :status :waiting-registration}
           schedule-reply))
    (is (= 1 (count intents)))
    (is (= :pending (:status intent)))
    (is (= :timer/register (:operation intent)))
    (is (= (:intent/id intent) (:idempotency-key intent)))
    (is (= instance-id
           (get-in intent [:module/correlation :module/instance-id])))
    (is (= :scheduled
           (get-in after-receipt
                   [:kernel/modules :records instance-id :module/state
                    :timers :timer-1 :status])))
    (is (= :fired (:status fire-reply)))
    (is (= fire-reply duplicate-fire))
    (is (= after-fire-offset after-duplicate-fire-offset))
    (is (true? (:late? late-cancel)))
    (is (= :fired
           (get-in (scheduler-state runtime instance-id)
                   [:timers :timer-1 :status])))
    (is (= [{:result/type :cancel :prior-status :fired}]
           (get-in (scheduler-state runtime instance-id)
                   [:timers :timer-1 :late-results])))
    (is (= 1 (count (filter #(= (:intent/id intent) (:intent/id %))
                            (vals (:receipts
                                   (coordinator/read-kernel-state runtime)))))))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)
                             (:context environment)))
    (is (= (coordinator/read-kernel-state runtime)
           (coordinator/restore-state-with-context log
                                                   (:context environment))))
    (dispatcher/close-dispatcher! dispatch)))

(deftest module-intents-have-distinct-stable-effect-identities
  (let [log (journal/memory-journal)
        {:keys [runtime] :as environment} (support/environment log)
        instance-id (support/install! environment scheduler/spec-v2
                                      :idempotency
                                      "ks23:idempotency-install")
        _ (schedule! runtime instance-id :timer-a "ks23:idempotency-a" :normal)
        _ (schedule! runtime instance-id :timer-b "ks23:idempotency-b" :normal)
        intents (support/child-intents runtime instance-id)
        boundary (adapter/mock-adapter)
        dispatch (timer-dispatcher runtime boundary)
        receipts (mapv #(dispatcher/dispatch-intent!
                         dispatch (:intent/id %))
                       intents)]
    (is (= 2 (count intents)))
    (is (= (set (map :intent/id intents))
           (set (map :idempotency-key intents))))
    (is (= 2 (count (set (map :idempotency-key intents)))))
    (is (every? some? (map :idempotency-key intents)))
    (is (= 2 (count @(:operations boundary))))
    (is (= 2 (count (set (map :receipt/id receipts)))))
    (is (every? #(= :succeeded (:status %)) receipts))
    (is (= (coordinator/read-kernel-state runtime)
           (coordinator/restore-state-with-context log
                                                   (:context environment))))
    (dispatcher/close-dispatcher! dispatch)))

(deftest scheduler-cancel-before-fired-produces-one-late-result
  (let [log (journal/memory-journal)
        {:keys [runtime] :as environment} (support/environment log)
        instance-id (support/install! environment scheduler/spec-v1
                                      :scheduler-order "ks23:order-install")
        _ (schedule! runtime instance-id :timer-2 "ks23:schedule-2")
        boundary (adapter/mock-adapter)
        {dispatch :dispatcher receipt :receipt}
        (dispatch-registration! runtime instance-id boundary)
        cancel-reply (support/module-command!
                      runtime instance-id :scheduler/cancel
                      {:timer/id :timer-2 :reason :caller-cancelled}
                      "ks23:cancel-2")
        late-fire (fire! dispatch runtime instance-id :timer-2
                         (:receipt/id receipt) 51 "ks23:late-fire-2")]
    (is (= :cancelled (:status cancel-reply)))
    (is (false? (:late? cancel-reply)))
    (is (= :cancelled (:status late-fire)))
    (is (true? (:late? late-fire)))
    (is (= [{:result/type :fired :prior-status :cancelled}]
           (get-in (scheduler-state runtime instance-id)
                   [:timers :timer-2 :late-results])))
    (is (empty? (filter #(= :module (:kind %))
                        (progress/pending-obligations
                         (coordinator/read-kernel-state runtime)
                         (:context environment)))))
    (dispatcher/close-dispatcher! dispatch)))

(defn- crash-fixture [label]
  (let [log (journal/memory-journal)
        {:keys [runtime] :as environment} (support/environment log)
        instance-id (support/install!
                     environment scheduler/spec-v1
                     (keyword (str "scheduler-" (name label)))
                     (str "ks23:crash-install:" (name label)))
        _ (schedule! runtime instance-id label
                     (str "ks23:crash-schedule:" (name label)))
        intent (first (support/child-intents runtime instance-id))
        boundary (retry-boundary)
        dispatch (timer-dispatcher runtime boundary)]
    (assoc environment :instance-id instance-id :intent intent
           :boundary boundary :dispatcher dispatch)))

(deftest scheduler-effect-crash-windows-reconcile-without-duplication
  (doseq [[label crash-point expected-calls]
          [[:before-effect :adapter/invoking [:reconcile :execute]]
           [:after-effect-before-receipt :adapter/returned
            [:execute :reconcile]]]]
    (testing (name label)
      (let [{:keys [journal catalog context instance-id intent
                    boundary dispatcher]}
            (crash-fixture label)
            crash
            (try
              (binding [checkpoint/*checkpoint-hook*
                        (fn [point _]
                          (when (= crash-point point)
                            (throw (Error. (name label)))))]
                (dispatcher/dispatch-intent! dispatcher (:intent/id intent)))
              nil
              (catch Error error error))
            _ (is (instance? Error crash))
            restarted (support/open-runtime journal catalog context)
            restarted-dispatcher (timer-dispatcher restarted boundary)
            receipt (dispatcher/dispatch-intent!
                     restarted-dispatcher (:intent/id intent))
            state (coordinator/read-kernel-state restarted)]
        (is (= expected-calls @(:calls boundary)))
        (is (= :succeeded (:status receipt)))
        (is (= :scheduled
               (get-in state [:kernel/modules :records instance-id :module/state
                              :timers label :status])))
        (is (= 1 (count (filter #(= (:intent/id intent) (:intent/id %))
                                (vals (:receipts state))))))
        (is (= state (coordinator/restore-state-with-context journal context)))
        (dispatcher/close-dispatcher! dispatcher)
        (dispatcher/close-dispatcher! restarted-dispatcher))))
  (testing "Receipt batch durable before in-memory publication"
    (let [{:keys [journal runtime catalog context instance-id intent
                  boundary dispatcher]}
          (crash-fixture :receipt-before-publication)
          crash
          (try
            (binding [checkpoint/*checkpoint-hook*
                      (fn [point data]
                        (when (and (= :journal/appended point)
                                   (= :receipt/record (:command/type data)))
                          (throw (Error. "receipt append crash"))))]
              (dispatcher/dispatch-intent! dispatcher (:intent/id intent)))
            nil
            (catch Error error error))
          stale (coordinator/read-kernel-state runtime)
          restarted (support/open-runtime journal catalog context)
          state (coordinator/read-kernel-state restarted)
          restarted-dispatcher (timer-dispatcher restarted boundary)
          receipt (dispatcher/dispatch-intent!
                   restarted-dispatcher (:intent/id intent))]
      (is (instance? Error crash))
      (is (= :waiting-registration
             (get-in stale [:kernel/modules :records instance-id :module/state
                            :timers :receipt-before-publication :status])))
      (is (= :scheduled
             (get-in state [:kernel/modules :records instance-id :module/state
                            :timers :receipt-before-publication :status])))
      (is (= [:execute] @(:calls boundary)))
      (is (= :succeeded (:status receipt)))
      (is (= 1 (count (filter #(= (:intent/id intent) (:intent/id %))
                              (vals (:receipts state))))))
      (is (= state (coordinator/restore-state-with-context journal context)))
      (dispatcher/close-dispatcher! dispatcher)
      (dispatcher/close-dispatcher! restarted-dispatcher))))

(deftest scheduler-owner-revoke-and-timeout-have-finite-explicit-exits
  (testing "owner revoke cancels the Intent and manualizes local work"
    (let [log (journal/memory-journal)
          {:keys [runtime context] :as environment} (support/environment log)
          instance-id (support/install! environment scheduler/spec-v1
                                        :scheduler-owner
                                        "ks23:owner-install")
          _ (schedule! runtime instance-id :owner-timer "ks23:owner-schedule")
          intent (first (support/child-intents runtime instance-id))
          _ (coordinator/submit-command!
             runtime {:command/type :generation/revoke
                      :generation/id support/generation-id
                      :reason :operator}
             "ks23:owner-revoke")
          state (coordinator/read-kernel-state runtime)]
      (is (= :revoked
             (get-in state [:generations support/generation-id
                            :generation/status])))
      (is (= :cancelled (get-in state [:intents (:intent/id intent) :status])))
      (is (= :manual-reconciliation
             (get-in state [:kernel/modules :records instance-id :module/state
                            :timers :owner-timer :status])))
      (is (empty? (filter #(= :module (:kind %))
                          (progress/pending-obligations state context))))
      (is (= state (progress/assert-finite-exits! state context)))
      (is (= state (coordinator/restore-state-with-context log context)))
      (let [retired (coordinator/submit-command!
                     runtime {:command/type :module/retire
                              :module/instance-id instance-id
                              :reason :owner-terminal}
                     "ks23:owner-retire")]
        (is (= :retired (:module/status retired)))
        (is (= :released
               (get-in (coordinator/read-kernel-state runtime)
                       [:borrowers [:module instance-id] :status]))))))
  (testing "deadline timeout terminalizes the generic Module obligation"
    (let [log (journal/memory-journal)
          {:keys [runtime context] :as environment} (support/environment log)
          instance-id (support/install! environment scheduler/spec-v2
                                        :scheduler-timeout
                                        "ks23:timeout-install")
          _ (schedule! runtime instance-id :timeout-timer
                       "ks23:timeout-schedule" :normal)
          _ (schedule! runtime instance-id :surviving-timer
                       "ks23:timeout-survivor-schedule" :normal)
          timeout-reply
          (coordinator/submit-command!
           runtime {:command/type :progress/timeout :kind :module
                    :id [instance-id :timeout-timer] :now 60}
           "ks23:timeout")
          state (coordinator/read-kernel-state runtime)]
      (is (= :manual-reconciliation (:status timeout-reply)))
      (is (= :active
             (get-in state [:kernel/modules :records instance-id :module/status])))
      (is (= :manual-reconciliation
             (get-in state [:kernel/modules :records instance-id :module/state
                            :timers :timeout-timer :status])))
      (is (= :waiting-registration
             (get-in state [:kernel/modules :records instance-id :module/state
                            :timers :surviving-timer :status])))
      (is (= #{[instance-id :surviving-timer]}
             (set (map :id (filter #(= :module (:kind %))
                                  (progress/pending-obligations
                                   state context))))))
      (is (= state (progress/assert-finite-exits! state context)))
      (is (= state (coordinator/restore-state-with-context log context))))))

(deftest production-progress-context-timeouts-exactly-one-local-obligation
  (let [log (journal/memory-journal)
        catalog (support/module-catalog)
        context (support/runtime-context)
        started (supervisor/start-runtime!
                 {:journal log :trusted-catalogs [catalog]
                  :bootstrap-secret support/bootstrap-secret
                  :module/runtime-context context
                  :adapters {} :policies {}})
        runtime (:runtime started)
        build (support/provision! runtime catalog)
        environment {:runtime runtime :catalog catalog :context context
                     :build build}
        quota-id (support/install! environment deadline-quota/spec-v1
                                   :progress-runtime
                                   "ks23:progress-runtime-install")
        _ (support/module-command!
           runtime quota-id :deadline-quota/reserve
           {:reservation/id :due-first :units 3 :deadline 10}
           "ks23:progress-runtime-r1")
        _ (support/module-command!
           runtime quota-id :deadline-quota/reserve
           {:reservation/id :due-later :units 4 :deadline 20}
           "ks23:progress-runtime-r2")
        recovery (supervisor/recover-runtime!
                  {:runtime runtime :adapters {} :policies {}
                   :bootstrap-secret support/bootstrap-secret
                   :require-progress-contract? true})
        first-count (supervisor/drive-logical-time-once! runtime 10)
        after-first (coordinator/read-kernel-state runtime)
        remaining (filter #(= :module (:kind %))
                          (progress/pending-obligations after-first context))
        second-count (supervisor/drive-logical-time-once! runtime 20)
        final-state (coordinator/read-kernel-state runtime)
        canonical (equivalence/kernel-spec-observe final-state nil context)]
    (is (map? recovery))
    (is (= 1 first-count))
    (is (= :active
           (get-in after-first [:kernel/modules :records quota-id :module/status])))
    (is (= :manual-reconciliation
           (get-in after-first [:kernel/modules :records quota-id :module/state
                                :reservations :due-first :status])))
    (is (= :reserved
           (get-in after-first [:kernel/modules :records quota-id :module/state
                                :reservations :due-later :status])))
    (is (= #{[quota-id :due-later]} (set (map :id remaining))))
    (is (= 1 second-count))
    (is (= :manual-reconciliation
           (get-in final-state [:kernel/modules :records quota-id :module/state
                                :reservations :due-later :status])))
    (is (= :active
           (get-in final-state [:kernel/modules :records quota-id :module/status])))
    (is (equivalence/p-equivalent? final-state canonical nil context))
    (is (= final-state
           (coordinator/restore-state-with-context log context)))
    (coordinator/close-coordinator! runtime)))

(deftest pending-obligation-requires-declared-timeout-control
  (let [spec
        (module-runtime/with-module-spec-id
         (-> deadline-quota/spec-v1
             (dissoc :module/spec-id)
             (update :control-schemas dissoc :module/obligation-timeout)
             (update :control-reply-schemas dissoc
                     :module/obligation-timeout)))
        environment (custom-environment [spec] deadline-quota/handler-vars)
        {:keys [runtime context]} environment
        instance-id (support/install! environment spec :timeout-contract
                                      "ks23:timeout-contract-install")
        _ (support/module-command!
           runtime instance-id :deadline-quota/reserve
           {:reservation/id :missing-timeout :units 1 :deadline 10}
           "ks23:timeout-contract-reserve")
        error
        (error-data
         #(progress/pending-obligations
           (coordinator/read-kernel-state runtime) context))]
    (is (= :module/obligation-timeout-contract (:error/type error)))))

(deftest p-equivalence-observes-independent-module-state
  (let [log (journal/memory-journal)
        {:keys [runtime context] :as environment} (support/environment log)
        quota-id (support/install! environment deadline-quota/spec-v1
                                   :p-equivalence-quota
                                   "ks23:p-equivalence-install")
        before (coordinator/read-kernel-state runtime)
        generation (get-in before [:generations (:active-generation before)])
        program (get-in before [:programs (:program/id generation)])
        oracle-base
        {:oracle/type :module/observable-trace-v3
         :initial {}
         :steps [{:op :module/install :module/instance-id quota-id
                  :module/status :active
                  :borrower/holdings {:lease-ids #{} :root-ids #{}}
                  :module/observable {:capacity 10 :reservations {}}}]}
        base-observable (equivalence/kernel-spec-observe before nil context)
        expected-before
        (equivalence/canonical-module-observable oracle-base)
        canonical-build
        (equivalence/canonical-build
         program {:module-oracle oracle-base} (:catalog/id generation))
        circular-error
        (error-data
         #(equivalence/canonical-build
           program {:modules expected-before} (:catalog/id generation)))
        seeded-error
        (error-data
         #(equivalence/canonical-module-observable
           {:oracle/type :module/observable-trace-v3
            :initial {quota-id {:module/status :active
                                :module/observable
                                {:capacity 10 :reservations {}}}}
            :steps []}))
        canonical (assoc base-observable :modules expected-before)
        _ (support/module-command!
           runtime quota-id :deadline-quota/reserve
           {:reservation/id :released :units 1 :deadline 10}
           "ks23:p-equivalence-reserve")
        _ (support/module-command!
           runtime quota-id :deadline-quota/release
           {:reservation/id :released :reason :completed}
           "ks23:p-equivalence-release")
        after (coordinator/read-kernel-state runtime)
        expected-after
        (equivalence/canonical-module-observable
         (update oracle-base :steps conj
                 {:op :module/observable-assoc-in
                  :module/instance-id quota-id
                  :path [:reservations :released]
                  :value {:reservation/id :released :units 1 :deadline 10
                          :status :released :work/remaining 0
                          :reason :completed}}))
        canonical-after (assoc base-observable :modules expected-after)
        with-root (assoc-in before
                            [:borrowers [:module quota-id] :root-ids]
                            #{:independent-module-root})
        expected-with-root
        (equivalence/canonical-module-observable
         (update oracle-base :steps conj
                 {:op :module/borrower-holdings
                  :module/instance-id quota-id
                  :lease-ids #{} :root-ids #{:independent-module-root}}))
        canonical-with-root
        (assoc base-observable :modules expected-with-root)]
    (is (kernel/valid-state? before context))
    (is (kernel/valid-state? after context))
    (is (progress/quiescent? before context))
    (is (progress/quiescent? after context))
    (is (= :cordure/equivalence-v0.6
           equivalence/equivalence-contract-id))
    (is (= expected-before (:modules base-observable)))
    (is (= expected-before (:modules canonical-build)))
    (is (= :equivalence/circular-module-oracle
           (:error/type circular-error)))
    (is (= :equivalence/module-oracle-grammar
           (:error/type seeded-error)))
    (is (= expected-after
           (:modules (equivalence/kernel-spec-observe after nil context))))
    (is (equivalence/p-equivalent? before canonical nil context))
    (is (kernel/valid-state? with-root context))
    (is (false? (equivalence/p-equivalent?
                 with-root canonical nil context)))
    (is (equivalence/p-equivalent?
         with-root canonical-with-root nil context))
    (is (false? (equivalence/p-equivalent? after canonical nil context)))
    (is (equivalence/p-equivalent? after canonical-after nil context))))

(deftest p-equivalence-oracle-expresses-authority-transfer
  (let [log (journal/memory-journal)
        {:keys [runtime context catalog build] :as environment}
        (support/environment log)
        source-id (support/install! environment scheduler/spec-v1
                                    :p-transfer
                                    "ks23:p-transfer-install")
        source-record (support/instance-record runtime source-id)
        upgraded
        (coordinator/submit-command!
         runtime
         {:command/type :module/upgrade :module/instance-id source-id
          :module/ref (select-keys scheduler/spec-v2
                                   module-runtime/module-ref-keys)
          :module/instance-key :p-transfer
          :catalog/id (:catalog/id catalog)
          :catalog-runtime/id
          (get-in build [:catalog-runtime :catalog-runtime/id])
          :generation/id (:generation/id source-record)
          :activation/id (:activation/id source-record)
          :grant/id (:grant/id source-record) :fence (:fence source-record)}
         "ks23:p-transfer-upgrade")
        target-id (:module/instance-id upgraded)
        state (coordinator/read-kernel-state runtime)
        base-steps
        [{:op :module/install :module/instance-id source-id
          :module/status :active :module/observable {}
          :borrower/holdings {:lease-ids #{} :root-ids #{}}}
         {:op :module/install :module/instance-id target-id
          :module/status :active :module/observable {}
          :borrower/holdings {:lease-ids #{} :root-ids #{}}}
         {:op :module/status :module/instance-id source-id
          :module/status :retired}]
        transfer-step
        {:op :module/transfer
         :source/module-instance-id source-id
         :target/module-instance-id target-id}
        without-transfer
        {:oracle/type :module/observable-trace-v3
         :initial {} :steps base-steps}
        with-transfer (update without-transfer :steps conj transfer-step)
        expected-with
        (equivalence/canonical-module-observable with-transfer)
        projection (equivalence/kernel-spec-observe state nil context)
        canonical-base (dissoc projection :modules)
        invalid-extra
        (error-data
         #(equivalence/canonical-module-observable
           (update with-transfer :steps
                   (fn [steps]
                     (conj (vec (butlast steps))
                           (assoc transfer-step :module/transfer-manifest
                                  :forbidden))))))]
    (is (= expected-with (:modules projection)))
    (is (false?
         (equivalence/p-equivalent?
          state
          (assoc canonical-base :modules
                 (equivalence/canonical-module-observable without-transfer))
          nil context)))
    (is (equivalence/p-equivalent?
         state (assoc canonical-base :modules expected-with) nil context))
    (is (= :equivalence/module-oracle-grammar
           (:error/type invalid-extra)))))

(deftest scheduler-owner-drain-has-an-explicit-child-intent-manual-path
  (let [log (journal/memory-journal)
        {:keys [runtime context] :as environment} (support/environment log)
        instance-id (support/install! environment scheduler/spec-v1
                                      :scheduler-drain "ks23:drain-install")
        _ (schedule! runtime instance-id :drain-timer "ks23:drain-schedule")
        intent (first (support/child-intents runtime instance-id))
        _ (coordinator/submit-command!
           runtime {:command/type :generation/drain
                    :generation/id support/generation-id}
           "ks23:drain")
        drained (coordinator/read-kernel-state runtime)
        _ (coordinator/submit-command!
           runtime {:command/type :intent/manual :intent/id (:intent/id intent)
                    :reason :owner-draining
                    :evidence {:module/instance-id instance-id}
                    :allowed-actions #{:query :reconcile}}
           "ks23:drain-intent-manual")
        state (coordinator/read-kernel-state runtime)]
    (is (= :draining
           (get-in drained [:generations support/generation-id
                            :generation/status])))
    (is (= :manual-reconciliation
           (get-in drained [:kernel/modules :records instance-id :module/state
                            :timers :drain-timer :status])))
    (is (= :pending (get-in drained [:intents (:intent/id intent) :status])))
    (is (= :manual-reconciliation
           (get-in state [:intents (:intent/id intent) :status])))
    (is (= :live
           (get-in state [:borrowers [:module instance-id] :status])))
    (is (empty? (filter #(= :module (:kind %))
                        (progress/pending-obligations state context))))
    (is (= state (progress/assert-finite-exits! state context)))
    (is (= state (coordinator/restore-state-with-context log context)))))

(deftest scheduler-v1-v2-upgrade-and-coexistence-replay-exactly
  (let [legacy-specs [scheduler/spec-v1 scheduler/spec-v2
                      deadline-quota/spec-v1]
        legacy-handlers (vec (concat scheduler/handler-vars
                                     deadline-quota/handler-vars))
        {:keys [journal runtime context catalog build] :as environment}
        (custom-environment legacy-specs legacy-handlers)
        v1-id (support/install! environment scheduler/spec-v1
                                :upgrade-source "ks23:upgrade-install-v1")
        _ (schedule! runtime v1-id :migrated-timer
                     "ks23:upgrade-schedule-v1")
        boundary (adapter/mock-adapter)
        {dispatch :dispatcher receipt :receipt}
        (dispatch-registration! runtime v1-id boundary)
        _ (fire! dispatch runtime v1-id :migrated-timer
                 (:receipt/id receipt) 50 "ks23:upgrade-fire")
        record (support/instance-record runtime v1-id)
        upgraded
        (coordinator/submit-command!
         runtime
         {:command/type :module/upgrade :module/instance-id v1-id
          :module/ref (select-keys scheduler/spec-v2
                                   module-runtime/module-ref-keys)
          :module/instance-key :upgrade-source
          :catalog/id (:catalog/id catalog)
          :catalog-runtime/id
          (get-in build [:catalog-runtime :catalog-runtime/id])
          :generation/id (:generation/id record)
          :activation/id (:activation/id record)
          :grant/id (:grant/id record) :fence (:fence record)}
         "ks23:upgrade-v1-v2")
        upgraded-id (:module/instance-id upgraded)
        upgrade-batch (journal/batch-by-request journal "ks23:upgrade-v1-v2")
        upgrade-event (some #(when (= :module/upgraded (:event/type %)) %)
                            (:events upgrade-batch))
        committed (some #(when (= :request/committed (:event/type %)) %)
                        (:events upgrade-batch))
        parallel-v2-id (support/install! environment scheduler/spec-v2
                                         :parallel-v2
                                         "ks23:parallel-v2-install")
        _ (schedule! runtime upgraded-id :v2-high
                     "ks23:v2-high-schedule" :high)
        state (coordinator/read-kernel-state runtime)]
    (is (not= v1-id upgraded-id parallel-v2-id))
    (is (= :retired
           (get-in state [:kernel/modules :records v1-id :module/status])))
    (is (= upgraded-id
           (get-in state [:kernel/modules :records v1-id :module/transfer-manifest
                          :target/module-instance-id])))
    (is (= upgraded-id
           (get-in upgrade-event [:module/transfer-manifest
                                  :target/module-instance-id])))
    (is (not (contains? (:command committed) :module/transfer-semantics)))
    (is (nil? (journal/batch-by-request
               journal
               (str "module-transfer-materialization:"
                    (canonical/sha256
                     [(:module/transfer-manifest upgrade-event)])))))
    (is (= :active
           (get-in state [:kernel/modules :records upgraded-id :module/status])))
    (is (= 2 (get-in state [:kernel/modules :records upgraded-id :module/version])))
    (is (= 2 (get-in state [:kernel/modules :records upgraded-id :module/state
                            :state/version])))
    (is (= :normal
           (get-in state [:kernel/modules :records upgraded-id :module/state
                          :timers :migrated-timer :priority])))
    (is (= :high
           (get-in state [:kernel/modules :records upgraded-id :module/state
                          :timers :v2-high :priority])))
    (is (= 2 (get-in state [:kernel/modules :records parallel-v2-id
                            :module/version])))
    (is (kernel/valid-state? state context))
    (is (= state (coordinator/restore-state-with-context journal context)))
    (dispatcher/close-dispatcher! dispatch)))

(deftest scheduler-live-upgrade-transfers-old-callback-authority
  (let [log (journal/memory-journal)
        {:keys [runtime context catalog build] :as environment}
        (support/environment log)
        old-id (support/install! environment scheduler/spec-v1
                                 :live-upgrade
                                 "ks23:live-upgrade-install")
        _ (schedule! runtime old-id :still-waiting
                     "ks23:live-upgrade-schedule")
        boundary (adapter/mock-adapter)
        {dispatch :dispatcher receipt :receipt}
        (dispatch-registration! runtime old-id boundary)
        old-subject (support/signal-subject runtime old-id)
        old-record (support/instance-record runtime old-id)
        upgraded
        (coordinator/submit-command!
         runtime
         {:command/type :module/upgrade :module/instance-id old-id
          :module/ref (select-keys scheduler/spec-v2
                                   module-runtime/module-ref-keys)
          :module/instance-key :live-upgrade
          :catalog/id (:catalog/id catalog)
          :catalog-runtime/id
          (get-in build [:catalog-runtime :catalog-runtime/id])
          :generation/id (:generation/id old-record)
          :activation/id (:activation/id old-record)
          :grant/id (:grant/id old-record) :fence (:fence old-record)}
         "ks23:live-upgrade-v1-v2")
        new-id (:module/instance-id upgraded)
        reply (dispatcher/deliver-module-signal!
               dispatch old-id :scheduler/fired old-subject
               {:timer/id :still-waiting :receipt/id (:receipt/id receipt)
                :fired-at 50}
               "ks23:live-upgrade-old-callback")
        state (coordinator/read-kernel-state runtime)]
    (is (not= old-id new-id))
    (is (= new-id
           (get-in state [:kernel/modules :records old-id :module/transfer-manifest
                          :target/module-instance-id])))
    (is (= :retired
           (get-in state [:kernel/modules :records old-id :module/status])))
    (is (= :active
           (get-in state [:kernel/modules :records new-id :module/status])))
    (is (= :fired (:status reply)))
    (is (= :scheduled
           (get-in state [:kernel/modules :records old-id :module/state
                          :timers :still-waiting :status])))
    (is (= :fired
           (get-in state [:kernel/modules :records new-id :module/state
                          :timers :still-waiting :status])))
    (is (= state (coordinator/restore-state-with-context log context)))
    (dispatcher/close-dispatcher! dispatch)))

(deftest current-empty-obligation-upgrade-persists-transfer-immediately
  (let [log (journal/memory-journal)
        {:keys [runtime catalog build context] :as environment}
        (support/environment log)
        old-id (support/install! environment scheduler/spec-v1
                                 :empty-live-transfer
                                 "ks23:empty-live-transfer-install")
        _ (schedule! runtime old-id :already-fired
                     "ks23:empty-live-transfer-schedule")
        boundary (adapter/mock-adapter)
        {dispatch :dispatcher receipt :receipt}
        (dispatch-registration! runtime old-id boundary)
        _ (fire! dispatch runtime old-id :already-fired (:receipt/id receipt)
                 50 "ks23:empty-live-transfer-first-fire")
        old-record (support/instance-record runtime old-id)
        upgraded
        (coordinator/submit-command!
         runtime
         {:command/type :module/upgrade :module/instance-id old-id
          :module/ref (select-keys scheduler/spec-v2
                                   module-runtime/module-ref-keys)
          :module/instance-key :empty-live-transfer
          :catalog/id (:catalog/id catalog)
          :catalog-runtime/id
          (get-in build [:catalog-runtime :catalog-runtime/id])
          :generation/id (:generation/id old-record)
          :activation/id (:activation/id old-record)
          :grant/id (:grant/id old-record) :fence (:fence old-record)}
         "ks23:empty-live-transfer-upgrade")
        new-id (:module/instance-id upgraded)
        state (coordinator/read-kernel-state runtime)
        manifest (get-in state [:kernel/modules :records old-id
                                :module/transfer-manifest])
        expanded-state
        (assoc-in state
                  [:kernel/modules :records old-id :module/transfer-manifest]
                  (assoc manifest :obligation-ids [:invented-obligation]))]
    (is (= #{:target/module-instance-id}
           (set (keys manifest))))
    (is (= new-id (:target/module-instance-id manifest)))
    (is (false? (kernel/valid-state? expanded-state context)))
    (is (= state
           (coordinator/restore-state-with-context
            log (support/runtime-context))))
    (dispatcher/close-dispatcher! dispatch)))

(deftest live-upgrade-rejects-a-target-without-source-signal-contract
  (let [target-spec
        (module-runtime/with-module-spec-id
         (-> scheduler/spec-v2
             (update :control-schemas dissoc :module/trusted-signal)
             (update :control-reply-schemas dissoc :module/trusted-signal)))
        {:keys [journal runtime catalog build] :as environment}
        (custom-environment [scheduler/spec-v1 target-spec]
                            scheduler/handler-vars)
        old-id (support/install! environment scheduler/spec-v1
                                 :missing-signal-target
                                 "ks23:missing-signal-install")
        _ (schedule! runtime old-id :live
                     "ks23:missing-signal-schedule")
        boundary (adapter/mock-adapter)
        {dispatch :dispatcher} (dispatch-registration! runtime old-id boundary)
        old-record (support/instance-record runtime old-id)
        before (journal/last-offset journal)
        error
        (error-data
         #(coordinator/submit-command!
           runtime
           {:command/type :module/upgrade :module/instance-id old-id
            :module/ref (select-keys target-spec
                                     module-runtime/module-ref-keys)
            :module/instance-key :missing-signal-target
            :catalog/id (:catalog/id catalog)
            :catalog-runtime/id
            (get-in build [:catalog-runtime :catalog-runtime/id])
            :generation/id (:generation/id old-record)
            :activation/id (:activation/id old-record)
            :grant/id (:grant/id old-record) :fence (:fence old-record)}
           "ks23:missing-signal-upgrade"))]
    (is (= :module/upgrade-control-contract (:error/type error)))
    (is (= before (journal/last-offset journal)))
    (is (= :active
           (:module/status (support/instance-record runtime old-id))))
    (dispatcher/close-dispatcher! dispatch)))

(deftest deadline-quota-is-a-distinct-finite-module-without-an-adapter
  (let [log (journal/memory-journal)
        {:keys [runtime context] :as environment} (support/environment log)
        quota-id (support/install! environment deadline-quota/spec-v1
                                   :quota "ks23:quota-install")
        reserve (support/module-command!
                 runtime quota-id :deadline-quota/reserve
                 {:reservation/id :r1 :units 4 :deadline 10}
                 "ks23:quota-reserve-r1")
        obligations (filter #(= :module (:kind %))
                            (progress/pending-obligations
                             (coordinator/read-kernel-state runtime) context))
        before-early-expire (journal/last-offset log)
        early-error (error-data
                     #(support/module-command!
                       runtime quota-id :deadline-quota/expire
                       {:reservation/id :r1 :now 9}
                       "ks23:quota-early-expire"))
        after-early-expire (journal/last-offset log)
        expired (support/module-command!
                 runtime quota-id :deadline-quota/expire
                 {:reservation/id :r1 :now 10}
                 "ks23:quota-expire-r1")
        _ (support/module-command!
           runtime quota-id :deadline-quota/reserve
           {:reservation/id :r2 :units 6 :deadline 20}
           "ks23:quota-reserve-r2")
        released (support/module-command!
                  runtime quota-id :deadline-quota/release
                  {:reservation/id :r2 :reason :caller-release}
                  "ks23:quota-release-r2")
        _ (support/module-command!
           runtime quota-id :deadline-quota/reserve
           {:reservation/id :r3 :units 8 :deadline 30}
           "ks23:quota-reserve-r3")
        before-capacity (journal/last-offset log)
        capacity-error
        (error-data #(support/module-command!
                      runtime quota-id :deadline-quota/reserve
                      {:reservation/id :r4 :units 3 :deadline 30}
                      "ks23:quota-over-capacity"))
        after-capacity (journal/last-offset log)
        _ (coordinator/submit-command!
           runtime {:command/type :generation/revoke
                    :generation/id support/generation-id :reason :operator}
           "ks23:quota-revoke")
        state (coordinator/read-kernel-state runtime)]
    (is (= :reserved (:status reserve)))
    (is (= #{[quota-id :r1]} (set (map :id obligations))))
    (is (= :deadline-quota/not-due (:error/type early-error)))
    (is (= before-early-expire after-early-expire))
    (is (= :expired (:status expired)))
    (is (= :released (:status released)))
    (is (= :deadline-quota/capacity (:error/type capacity-error)))
    (is (= before-capacity after-capacity))
    (is (= :manual-reconciliation
           (get-in state [:kernel/modules :records quota-id :module/state
                          :reservations :r3 :status])))
    (is (empty? (filter #(= :module (:kind %))
                        (progress/pending-obligations state context))))
    (is (kernel/valid-state? state context))
    (is (= state (progress/assert-finite-exits! state context)))
    (is (= state (coordinator/restore-state-with-context log context)))
    (is (= #{:r1 :r2 :r3}
           (set (keys (get-in (quota-state runtime quota-id)
                              [:reservations])))))))

(deftest scheduler-version-handler-event-and-payload-mutations-fail-before-write
  (testing "missing v1 decider"
    (let [log (journal/memory-journal)
          before (journal/last-offset log)
          error
          (error-data
           #(let [registry
                  (module-runtime/host-registry
                   {:handlers
                    (vec (remove #{#'scheduler/decide-v1}
                                 scheduler/handler-vars))
                    :schemas (merge scheduler/schema-vars
                                    deadline-quota/schema-vars)})]
              (module-runtime/inert-host registry [scheduler/spec-v1])))]
      (is (= :module/handler-missing (:error/type error)))
      (is (= before (journal/last-offset log)))))
  (testing "missing v1 evolver"
    (let [log (journal/memory-journal)
          before (journal/last-offset log)
          error
          (error-data
           #(let [registry
                  (module-runtime/host-registry
                   {:handlers
                    (vec (remove #{#'scheduler/evolve-v1}
                                 scheduler/handler-vars))
                    :schemas (merge scheduler/schema-vars
                                    deadline-quota/schema-vars)})]
              (module-runtime/inert-host registry [scheduler/spec-v1])))]
      (is (= :module/handler-missing (:error/type error)))
      (is (= before (journal/last-offset log)))))
  (testing "unknown exact Module version"
    (let [{:keys [journal runtime] :as environment}
          (support/environment (journal/memory-journal))
          before (journal/last-offset journal)
          ref (assoc (select-keys scheduler/spec-v1
                                  module-runtime/module-ref-keys)
                     :module/version 999)
          fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations support/generation-id :fence])
          error
          (error-data
           #(coordinator/submit-command!
             runtime
             {:command/type :module/install :module/ref ref
              :module/instance-key :unknown-version
              :catalog/id (get-in environment [:catalog :catalog/id])
              :catalog-runtime/id
              (get-in environment [:build :catalog-runtime
                                   :catalog-runtime/id])
              :generation/id support/generation-id
              :activation/id support/activation-id
              :grant/id support/grant-id :fence fence}
             "ks23:unknown-version"))]
      (is (= :module/spec-missing (:error/type error)))
      (is (= before (journal/last-offset journal)))))
  (testing "payload schema drift"
    (let [{:keys [journal runtime] :as environment}
          (support/environment (journal/memory-journal))
          instance-id (support/install! environment scheduler/spec-v1
                                        :payload-drift
                                        "ks23:payload-drift-install")
          before (journal/last-offset journal)
          error
          (error-data
           #(support/module-command!
             runtime instance-id :scheduler/schedule
             {:timer/id :drift :fire-at 1 :deadline 2 :payload {}
              :extra/key :forged}
             "ks23:payload-drift"))]
      (is (= :module/schema-invalid (:error/type error)))
      (is (= before (journal/last-offset journal)))))
  (doseq [[label handler expected]
          [[:unknown-event
            'ca.jhuo.cordure.ks23-module-test/unknown-event-decide
            :module/event-unknown]
           [:core-event-forgery
            'ca.jhuo.cordure.ks23-module-test/core-event-forgery-decide
            :module/event-grammar]]]
    (testing (name label)
      (let [mutation-spec
            (module-runtime/with-module-spec-id
             (assoc-in scheduler/spec-v1 [:handlers :decide]
                       (descriptor handler)))
            handlers (conj (vec scheduler/handler-vars)
                           (case label
                             :unknown-event #'unknown-event-decide
                             :core-event-forgery #'core-event-forgery-decide))
            {:keys [journal runtime] :as environment}
            (custom-environment [mutation-spec] handlers)
            instance-id (support/install!
                         environment mutation-spec label
                         (str "ks23:" (name label) ":install"))
            before (journal/last-offset journal)
            error (error-data #(schedule!
                                runtime instance-id label
                                (str "ks23:" (name label) ":command")))]
        (is (= expected (:error/type error)))
        (is (= before (journal/last-offset journal)))))))

(deftest scheduler-cannot-forge-host-controls-authority-or-another-module
  (let [log (journal/memory-journal)
        {:keys [runtime] :as environment} (support/environment log)
        scheduler-id (support/install! environment scheduler/spec-v1
                                       :authority-scheduler
                                       "ks23:authority-scheduler-install")
        quota-id (support/install! environment deadline-quota/spec-v1
                                   :authority-quota
                                   "ks23:authority-quota-install")
        before (journal/last-offset log)]
    (is (= :module/control-command-forbidden
           (:error/type
            (error-data
             #(support/module-command!
               runtime scheduler-id :module/receipt-delivery {}
               "ks23:forged-receipt-control")))))
    (is (= :module/signal-trusted-ingress-required
           (:error/type
            (error-data
             #(coordinator/submit-command!
               runtime {:command/type :module/signal
                        :module/instance-id scheduler-id
                        :signal/type :scheduler/fired
                        :signal/subject (support/signal-subject
                                         runtime scheduler-id)
                        :signal/payload {:timer/id :none :receipt/id :none
                                         :fired-at 1}}
               "ks23:forged-public-signal")))))
    (let [dispatch (timer-dispatcher runtime (adapter/mock-adapter))
          forged-subject (update (support/signal-subject runtime scheduler-id)
                                 :fence inc)]
      (is (= :module/signal-subject-mismatch
             (:error/type
              (error-data
               #(dispatcher/deliver-module-signal!
                 dispatch scheduler-id :scheduler/fired forged-subject
                 {:timer/id :none :receipt/id :none :fired-at 1}
                 "ks23:forged-fence")))))
      (dispatcher/close-dispatcher! dispatch))
    (is (= :module/command-unknown
           (:error/type
            (error-data
             #(support/module-command!
               runtime quota-id :scheduler/schedule
               {:timer/id :cross :fire-at 1 :deadline 2 :payload {}}
               "ks23:cross-module-command")))))
    (is (= before (journal/last-offset log)))
    (is (= {:capacity 10 :reservations {}}
           (quota-state runtime quota-id))))
  (testing "mediated Borrower authority rejects forged roots"
    (let [mutation-spec
          (module-runtime/with-module-spec-id
           (-> scheduler/spec-v1
               (assoc :capabilities
                      #{:kernel/intent-request :kernel/borrower-request})
               (assoc-in [:handlers :decide]
                         (descriptor
                          'ca.jhuo.cordure.ks23-module-test/borrower-forgery-decide))))
          handlers (conj (vec scheduler/handler-vars)
                         #'borrower-forgery-decide)
          {:keys [journal runtime] :as environment}
          (custom-environment [mutation-spec] handlers)
          instance-id (support/install! environment mutation-spec
                                        :borrower-forgery
                                        "ks23:borrower-forgery-install")
          before (journal/last-offset journal)
          error (error-data #(schedule! runtime instance-id :forged-root
                                        "ks23:borrower-forgery"))]
      (is (= :module/borrower-authority (:error/type error)))
      (is (= before (journal/last-offset journal)))
      (is (= #{} (get-in (coordinator/read-kernel-state runtime)
                         [:borrowers [:module instance-id] :root-ids]))))))

(defn- temp-path [prefix]
  (.toString (Files/createTempFile prefix ".edn"
                                   (make-array FileAttribute 0))))

(deftest scheduler-file-journal-and-fresh-jvm-observable-are-exact
  (let [path (temp-path "cordure-ks23-fresh")
        store (journal/file-journal path)
        {:keys [runtime context] :as environment} (support/environment store)
        scheduler-id (support/install! environment scheduler/spec-v1
                                       :fresh-scheduler
                                       "ks23:fresh-scheduler-install")
        quota-id (support/install! environment deadline-quota/spec-v1
                                   :fresh-quota "ks23:fresh-quota-install")
        _ (schedule! runtime scheduler-id :fresh-timer
                     "ks23:fresh-schedule")
        _ (support/module-command!
           runtime quota-id :deadline-quota/reserve
           {:reservation/id :fresh-reservation :units 2 :deadline 100}
           "ks23:fresh-quota-reserve")
        expected-state (coordinator/read-kernel-state runtime)
        expected-hash
        (canonical/sha256
         (equivalence/kernel-observable expected-state context))]
    (coordinator/close-coordinator! runtime)
    (let [reopened-store (journal/file-journal path)
          reopened (support/open-runtime reopened-store)
          reopened-state (coordinator/read-kernel-state reopened)]
      (is (= expected-state reopened-state))
      (is (= expected-hash
             (canonical/sha256
              (equivalence/kernel-observable reopened-state context))))
      (coordinator/close-coordinator! reopened))
    (let [{:keys [exit out err]}
          (shell/sh "clojure" "-M:test" "-m"
                    "ca.jhuo.cordure.fresh-jvm-ks23" path)]
      (is (zero? exit) err)
      (is (= expected-hash (last (remove empty? (.split out "\\R"))))))
    (is (.delete (java.io.File. path)))))

(deftest scheduler-checkpoint-old-v1-state-new-v2-suffix-and-compaction
  (let [journal-path (temp-path "cordure-ks23-checkpoint-journal")
        checkpoint-path (temp-path "cordure-ks23-checkpoint")
        store (journal/file-journal journal-path)
        {:keys [runtime context catalog build] :as environment}
        (support/environment store)
        v1-id (support/install! environment scheduler/spec-v1
                                :checkpoint-source
                                "ks23:checkpoint-v1-install")
        _ (schedule! runtime v1-id :checkpoint-timer
                     "ks23:checkpoint-v1-schedule")
        boundary (adapter/mock-adapter)
        {dispatch :dispatcher receipt :receipt}
        (dispatch-registration! runtime v1-id boundary)
        _ (fire! dispatch runtime v1-id :checkpoint-timer
                 (:receipt/id receipt) 50 "ks23:checkpoint-v1-fire")
        checkpoint-value (coordinator/create-checkpoint!
                          runtime :ks23-v1-checkpoint 2301)
        persisted-checkpoint
        (journal/write-checkpoint! checkpoint-path checkpoint-value)
        old-record (support/instance-record runtime v1-id)
        upgraded
        (coordinator/submit-command!
         runtime
         {:command/type :module/upgrade :module/instance-id v1-id
          :module/ref (select-keys scheduler/spec-v2
                                   module-runtime/module-ref-keys)
          :module/instance-key :checkpoint-source
          :catalog/id (:catalog/id catalog)
          :catalog-runtime/id
          (get-in build [:catalog-runtime :catalog-runtime/id])
          :generation/id (:generation/id old-record)
          :activation/id (:activation/id old-record)
          :grant/id (:grant/id old-record) :fence (:fence old-record)}
         "ks23:checkpoint-upgrade")
        upgraded-id (:module/instance-id upgraded)
        _ (schedule! runtime upgraded-id :checkpoint-v2-timer
                     "ks23:checkpoint-v2-schedule" :high)
        expected (coordinator/read-kernel-state runtime)
        checkpoint-offset (:journal/offset persisted-checkpoint)]
    (dispatcher/close-dispatcher! dispatch)
    (coordinator/close-coordinator! runtime)
    (let [compaction (journal/compact-file-journal!
                      store checkpoint-offset (constantly false))
          compacted-store (journal/file-journal journal-path)
          checkpoint-read (journal/read-checkpoint checkpoint-path)
          restarted (coordinator/trusted-coordinator-with-context
                     compacted-store checkpoint-read [catalog]
                     support/bootstrap-secret context)]
      (is (pos? (:removed compaction)))
      (is (= persisted-checkpoint checkpoint-read))
      (is (= expected (coordinator/read-kernel-state restarted)))
      (is (= :high
             (get-in expected [:kernel/modules :records upgraded-id :module/state
                               :timers :checkpoint-v2-timer :priority])))
      (is (= expected
             (coordinator/restore-state-with-context
              compacted-store checkpoint-read context)))
      (coordinator/close-coordinator! restarted))
    (is (.delete (java.io.File. journal-path)))
    (is (.delete (java.io.File. checkpoint-path)))))

(deftest terminal-record-grammar-and-module-manual-status-are-observable
  (let [log (journal/memory-journal)
        {:keys [runtime context] :as environment} (support/environment log)
        active-id (support/install! environment scheduler/spec-v2
                                    :manual-observable
                                    "ks23:manual-observable-install")
        active-state (coordinator/read-kernel-state runtime)
        active-record (get-in active-state [:kernel/modules :records active-id])
        manual-state (assoc-in active-state
                               [:kernel/modules :records active-id :module/status]
                               :manual-reconciliation)
        _ (is (false? (equivalence/k-equivalent?
                       active-state manual-state context)))
        _ (is (= :manual-reconciliation
                 (get-in (equivalence/kernel-observable manual-state context)
                         [:manual :modules active-id :module/status])))
        _ (coordinator/submit-command!
           runtime {:command/type :module/retire
                    :module/instance-id active-id :reason :grammar-test}
           "ks23:manual-observable-retire")
        retired-state (coordinator/read-kernel-state runtime)
        retired-record (get-in retired-state [:kernel/modules :records active-id])
        forged-state (assoc-in retired-state
                               [:kernel/modules :records active-id :illegal] true)
        missing-target-id
        (canonical/content-id :module-instance {:missing/successor true})
        forged-transfer
        {:target/module-instance-id missing-target-id}
        forged-transfer-state
        (assoc-in retired-state
                  [:kernel/modules :records active-id :module/transfer-manifest]
                  forged-transfer)
        poisoned-context
        (assoc (support/runtime-context)
               :module-active-index
               (atom {:entries [{:modules (:kernel/modules forged-state)
                                 :active-instance-ids []
                                 :records-validated? true}]}))
        forged-active-index-state
        (assoc-in retired-state [:kernel/modules :active-ids] #{active-id})
        forged-borrower-state
        (assoc-in retired-state [:borrowers [:module active-id] :status] :live)
        orphan-id :orphan-module
        orphan-state
        (assoc-in (kernel/initial-state) [:borrowers [:module orphan-id]]
                  {:borrower/id [:module orphan-id]
                   :borrower/type :module
                   :generation/id :orphan-generation
                   :activation/id :orphan-activation
                   :lease-ids #{} :root-ids #{} :status :released})]
    (is (false? (kernel/valid-state? forged-state context)))
    (is (false? (kernel/valid-state? forged-transfer-state context)))
    (is (= :module/transfer-invalid
           (:error/type
            (error-data
             #(checkpoint-schema/assert-state-for-schema!
               context checkpoint-schema/current-schema-version
               forged-transfer-state)))))
    (is (= :module/record-grammar
           (:error/type
            (error-data
             #(checkpoint-schema/assert-state-for-schema!
               context checkpoint-schema/current-schema-version
               forged-state)))))
    (is (= :module/record-invalid
           (:error/type
            (error-data
             #(module-runtime/assert-module-record!
               (assoc retired-record :module/transfer-manifest nil))))))
    (is (= :module/record-grammar
           (:error/type
            (error-data
             #(module-runtime/assert-module-record!
               (assoc active-record :module/successor-id nil))))))
    (is (false? (kernel/valid-state? forged-state poisoned-context)))
    (is (= :module/runtime-context
           (:error/type
            (error-data
             #(checkpoint-schema/assert-runtime-context!
               poisoned-context)))))
    (is (false? (kernel/valid-state? forged-active-index-state context)))
    (is (= :module/active-index
           (:error/type
            (error-data
             #(checkpoint-schema/assert-state-structure!
               context forged-active-index-state)))))
    (is (false? (kernel/valid-state? forged-borrower-state context)))
    (is (false? (kernel/valid-state? orphan-state context)))
    (is (= :module/borrower-orphan
           (:error/type
            (error-data
             #(checkpoint-schema/assert-state-structure!
               context orphan-state)))))
    (is (some #(= :module/borrower-orphan (:invariant %))
              (kernel/invariant-errors orphan-state context)))
    (is (nil? (:module-active-index context)))))

(defn- sample-stats [samples]
  (let [count' (count samples)
        mean (/ (reduce + samples) (double count'))
        variance (/ (reduce + (map #(let [delta (- % mean)]
                                      (* delta delta))
                                   samples))
                    (double count'))
        ordered (vec (sort samples))]
    {:samples count'
     :mean-ns mean
     :median-ns (double (nth ordered (quot count' 2)))
     :stddev-ns (Math/sqrt variance)
     :coefficient-of-variation (if (zero? mean) 0.0
                                   (/ (Math/sqrt variance) mean))}))

(defn- route-samples [runtime instance-id prefix]
  (let [sequence (atom 0)
        run (fn []
              (let [index (swap! sequence inc)]
                (support/module-command!
                 runtime instance-id :scheduler/schedule
                 {:timer/id (keyword (str prefix "-timer-" index))
                  :fire-at 1 :deadline 2 :payload {} :priority :normal}
                 (str prefix "-request-" index))))]
    (dotimes [_ 5] (run))
    (vec
     (for [_ (range 21)]
       (let [started (System/nanoTime)]
         (run)
         (double (- (System/nanoTime) started)))))))

(defn performance-report []
  (let [mutation-spec
        (module-runtime/with-module-spec-id
         (assoc-in scheduler/spec-v2 [:handlers :invariants]
                   (descriptor
                    'ca.jhuo.cordure.ks23-module-test/counting-invariants)))
        handlers (conj (vec scheduler/handler-vars) #'counting-invariants)
        {:keys [runtime] :as environment}
        (custom-environment [mutation-spec] handlers)
        {baseline-runtime :runtime :as baseline-environment}
        (custom-environment [mutation-spec] handlers)
        historical-count 32]
    (doseq [index (range historical-count)]
      (let [instance-id
            (support/install! environment mutation-spec
                              (keyword (str "historical-" index))
                              (str "ks23:performance-install:" index))]
        (coordinator/submit-command!
         runtime {:command/type :module/retire
                  :module/instance-id instance-id :reason :historical}
         (str "ks23:performance-retire:" index))))
    (let [active-id (support/install! environment mutation-spec
                                      :performance-active
                                      "ks23:performance-active-install")
          baseline-id (support/install! baseline-environment mutation-spec
                                        :performance-active
                                        "ks23:performance-baseline-install")
          _ (reset! projection-calls 0)
          record-validations (atom 0)
          retired-record-validations (atom 0)
          borrower-table-scans (atom 0)
          retired-canonical-traversals (atom 0)
          retired-edn-traversals (atom 0)
          assert-record! module-runtime/assert-module-record!
          canonical-value canonical/canonical-value
          edn-value? canonical/edn-value?
          retired-record?
          (fn [value]
            (and (map? value)
                 (some (fn [[key item]]
                         (and (= :module/status key) (= :retired item)))
                       value)
                 (some (fn [[key _]] (= :module/instance-id key)) value)
                 (some (fn [[key _]] (= :module/spec-id key)) value)))
          borrower-records-var
          (ns-resolve 'ca.jhuo.cordure.kernel 'borrower-invariant-records)
          borrower-records @borrower-records-var
          _ (with-redefs-fn
              {#'module-runtime/assert-module-record!
               (fn [record]
                 (swap! record-validations inc)
                 (when (not= :active (:module/status record))
                   (swap! retired-record-validations inc))
                 (assert-record! record))
               borrower-records-var
               (fn [state]
                 (swap! borrower-table-scans inc)
                 (borrower-records state))
               #'canonical/canonical-value
               (fn [value]
                 (when (retired-record? value)
                   (swap! retired-canonical-traversals inc))
                 (canonical-value value))
               #'canonical/edn-value?
               (fn [value]
                 (when (retired-record? value)
                   (swap! retired-edn-traversals inc))
                 (edn-value? value))}
              #(support/module-command!
                runtime active-id :scheduler/schedule
                {:timer/id :projection-proof :fire-at 1 :deadline 2 :payload {}
                 :priority :normal}
                "ks23:performance-projection-proof"))
          calls @projection-calls
          baseline (route-samples baseline-runtime baseline-id
                                  "ks23-performance-baseline")
          historical (route-samples runtime active-id
                                    "ks23-performance-historical")]
      {:historical-instances historical-count
       :active-instances 1
       :historical-records-scanned-per-hot-command
       @retired-record-validations
       :global-borrower-table-scans-per-hot-command @borrower-table-scans
       :retired-module-record-traversals-per-hot-command
       (+ @retired-canonical-traversals @retired-edn-traversals)
       :retired-module-record-canonical-traversals
       @retired-canonical-traversals
       :retired-module-record-edn-traversals @retired-edn-traversals
       :module-record-validations @record-validations
       :executable-invariant-calls calls
       :expected-determinism-probe-calls 2
       :route/baseline (sample-stats baseline)
       :route/with-historical (sample-stats historical)
       :route/mean-ratio
       (/ (get-in (sample-stats historical) [:mean-ns])
          (get-in (sample-stats baseline) [:mean-ns]))})))

(deftest touched-instance-routing-does-not-scan-historical-instances
  (let [report (performance-report)]
    (is (= 32 (:historical-instances report)))
    (is (= 1 (:active-instances report)))
    (is (= (:expected-determinism-probe-calls report)
           (:executable-invariant-calls report)))
    (is (zero? (:historical-records-scanned-per-hot-command report)))
    (is (zero? (:global-borrower-table-scans-per-hot-command report)))
    (is (zero? (:retired-module-record-traversals-per-hot-command report)))
    (is (= 21 (get-in report [:route/baseline :samples])))
    (is (= 21 (get-in report [:route/with-historical :samples])))
    (is (every? pos? [(get-in report [:route/baseline :mean-ns])
                      (get-in report [:route/with-historical :mean-ns])]))))
