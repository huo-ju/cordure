(ns ca.jhuo.cordure.module-seam-test
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.kernel.event-types :as kernel-event-types]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.progress :as progress]
            [clojure.test :refer [deftest is testing]]))

(defn ^{:cordure/schema-id :fixture.generic.command/v1}
  command-schema? [value]
  (and (map? value) (= #{:amount} (set (keys value)))
       (pos-int? (:amount value))))

(defn ^{:cordure/schema-id :fixture.generic.event/v1}
  event-schema? [value]
  (command-schema? value))

(defn ^{:cordure/schema-id :fixture.generic.reply/v1}
  reply-schema? [value]
  (and (map? value) (= #{:value} (set (keys value)))
       (nat-int? (:value value))))

(defn ^{:cordure/schema-id :fixture.generic.state/v1}
  state-v1-schema? [value]
  (and (map? value) (= #{:value :pending} (set (keys value)))
       (nat-int? (:value value)) (nat-int? (:pending value))))

(defn ^{:cordure/schema-id :fixture.generic.state/v2}
  state-v2-schema? [value]
  (and (map? value) (= #{:value :pending :revision} (set (keys value)))
       (nat-int? (:value value)) (nat-int? (:pending value))
       (= 2 (:revision value))))

(defn ^{:cordure/schema-id :fixture.generic.signal/v1}
  signal-schema? [value]
  (and (map? value)
       (= #{:signal/type :signal/subject :signal/payload}
          (set (keys value)))
       (keyword? (:signal/type value))
       (= #{:generation/id :activation/id :fence}
          (set (keys (:signal/subject value))))
       (command-schema? (:signal/payload value))))

(defn ^{:cordure/schema-id :fixture.generic.lifecycle/v1}
  lifecycle-schema? [value]
  (and (map? value)
       (= #{:event/type :subject/id :subject/fence} (set (keys value)))
       (keyword? (:event/type value))
       (nat-int? (:subject/fence value))))

(defn ^{:cordure/schema-id :fixture.generic.receipt/v1}
  receipt-schema? [value]
  (and (map? value)
       (= #{:receipt/id :intent/id :operation/id :status :correlation/key}
          (set (keys value)))
       (contains? #{:succeeded :failed} (:status value))))

(defn ^{:cordure/schema-id :fixture.generic.obligation-timeout/v1}
  obligation-timeout-schema? [value]
  (and (map? value)
       (= #{:obligation/id :now :deadline :timeout-policy :reason}
          (set (keys value)))
       (= :fixture/settle (:obligation/id value))
       (number? (:now value)) (number? (:deadline value))
       (= :manual-reconciliation (:timeout-policy value))
       (keyword? (:reason value))))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/decide
        :cordure/registry-version 1}
  fixture-decide [local-state _authority-view command]
  (let [amount (get-in command [:module/payload :amount])
        operation (:module/command-type command)]
    (cond
      (= :fixture/request operation)
      {:module/events []
       :kernel/requests
       [{:request/type :kernel/intent-request
         :correlation/key :fixture/request
         :payload {:adapter :fixture/adapter
                   :operation :fixture/operation
                   :payload {:amount amount}
                   :recovery-policy :required}}]
       :reply {:value (:value local-state)}}

      (= :fixture/protect operation)
      {:module/events []
       :kernel/requests
       [{:request/type :kernel/borrower-request
         :correlation/key :fixture/protect
         :payload {:lease-ids #{} :root-ids #{}}}]
       :reply {:value (:value local-state)}}

      (= :module/trusted-signal operation)
      (let [amount (get-in command [:module/payload :signal/payload :amount])]
        {:module/events [{:module/event-type :fixture/incremented
                          :module/payload {:amount amount}}]
         :kernel/requests []
         :reply {:value (+ (:value local-state) amount)}})

      (= :module/lifecycle-notification operation)
      {:module/events [{:module/event-type :fixture/incremented
                        :module/payload {:amount 1}}]
       :kernel/requests []
       :reply {:value (inc (:value local-state))}}

      (= :module/receipt-delivery operation)
      {:module/events [{:module/event-type :fixture/incremented
                        :module/payload {:amount 1}}]
       :kernel/requests []
       :reply {:value (inc (:value local-state))}}

      (= :module/obligation-timeout operation)
      {:module/events [{:module/event-type :fixture/settled
                        :module/payload {:amount (:pending local-state)}}]
       :kernel/requests []
       :reply {:value (:value local-state)}}

      :else
      (let [event-type (case operation
                         :fixture/increment :fixture/incremented
                         :fixture/settle :fixture/settled)
            next-value (case operation
                         :fixture/increment (+ (:value local-state) amount)
                         :fixture/settle (:value local-state))]
        {:module/events [{:module/event-type event-type
                          :module/payload {:amount amount}}]
         :kernel/requests []
         :reply {:value next-value}}))))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/evolve
        :cordure/registry-version 1}
  fixture-evolve [local-state event]
  (let [amount (get-in event [:module/payload :amount])]
    (case (:module/event-type event)
      :fixture/incremented
      (-> local-state (update :value + amount) (update :pending + amount))
      :fixture/settled
      (update local-state :pending #(max 0 (- % amount))))))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/failing-receipt-decide
        :cordure/registry-version 1}
  failing-receipt-decide [local-state authority-view command]
  (if (= :module/receipt-delivery (:module/command-type command))
    (throw (ex-info "fixture receipt notification failure"
                    {:error/type :fixture/receipt-notification-failed}))
    (fixture-decide local-state authority-view command)))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/failing-lifecycle-decide
        :cordure/registry-version 1}
  failing-lifecycle-decide [local-state authority-view command]
  (if (= :module/lifecycle-notification (:module/command-type command))
    (throw (ex-info "fixture lifecycle notification failure"
                    {:error/type :fixture/lifecycle-notification-failed}))
    (fixture-decide local-state authority-view command)))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/unknown-lifecycle-event-decide
        :cordure/registry-version 1}
  unknown-lifecycle-event-decide [local-state authority-view command]
  (if (= :module/lifecycle-notification (:module/command-type command))
    {:module/events [{:module/event-type :fixture/unknown
                      :module/payload {:amount 1}}]
     :kernel/requests []
     :reply {:value (:value local-state)}}
    (fixture-decide local-state authority-view command)))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/failing-receipt-evolve
        :cordure/registry-version 1}
  failing-receipt-evolve [_local-state _event]
  (throw (ex-info "fixture receipt evolve failure"
                  {:error/type :fixture/evolve-failed})))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/invalid-receipt-evolve
        :cordure/registry-version 1}
  invalid-receipt-evolve [_local-state _event]
  {:outside :fixture-state-schema})

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/invariants
        :cordure/registry-version 1}
  fixture-invariants [local-state _authority-view]
  (cond-> []
    (> (:pending local-state) (:value local-state))
    (conj {:invariant :fixture/pending-exceeds-value})))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/failing-receipt-invariants
        :cordure/registry-version 1}
  failing-receipt-invariants [local-state _authority-view]
  (cond-> []
    (pos? (:pending local-state))
    (conj {:invariant :fixture/receipt-state-forbidden})))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/terminal-invariant-violation
        :cordure/registry-version 1}
  terminal-invariant-violation [_local-state authority-view]
  (if (contains? #{:manual-reconciliation :retired}
                 (:module/status authority-view))
    [{:invariant :fixture/terminal-projection-must-not-run}]
    []))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.module-seam-test/terminal-invariant-throws
        :cordure/registry-version 1}
  terminal-invariant-throws [_local-state authority-view]
  (if (contains? #{:manual-reconciliation :retired}
                 (:module/status authority-view))
    (throw (ex-info "terminal invariant projection must not run"
                    {:error/type :fixture/terminal-invariant-called}))
    []))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/obligations
        :cordure/registry-version 1}
  fixture-obligations [local-state _authority-view]
  (if (pos? (:pending local-state))
    [{:obligation/id :fixture/settle
      :status :pending :work/remaining (:pending local-state)
      :deadline 100 :timeout-policy :manual-reconciliation}]
    []))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/observable
        :cordure/registry-version 1}
  fixture-observable [local-state _authority-view]
  (select-keys local-state [:value :pending :revision]))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/migrate
        :cordure/registry-version 1}
  fixture-migrate [local-state]
  (assoc local-state :revision 2))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/bad-obligations
        :cordure/registry-version 1}
  bad-obligations [_local-state _authority-view]
  [{:obligation/id :fixture/bad :status :pending :work/remaining 0
    :deadline 100 :timeout-policy :manual-reconciliation}])

(defn descriptor [handler]
  {:registry/key handler :registry/version 1})

(def common-handlers
  {:decide (descriptor 'ca.jhuo.cordure.module-seam-test/decide)
   :evolve (descriptor 'ca.jhuo.cordure.module-seam-test/evolve)
   :invariants (descriptor 'ca.jhuo.cordure.module-seam-test/invariants)
   :obligations (descriptor 'ca.jhuo.cordure.module-seam-test/obligations)
   :observable (descriptor 'ca.jhuo.cordure.module-seam-test/observable)})

(defn spec [version state-schema initial-state migrations]
  (module-runtime/with-module-spec-id
   {:module-spec/schema 3 :module/id :fixture/generic
    :module/version version :state-schema state-schema
    :initial-state initial-state
    :command-schemas {:fixture/increment :fixture.generic.command/v1
                      :fixture/settle :fixture.generic.command/v1
                      :fixture/request :fixture.generic.command/v1
                      :fixture/protect :fixture.generic.command/v1}
    :reply-schemas {:fixture/increment :fixture.generic.reply/v1
                    :fixture/settle :fixture.generic.reply/v1
                    :fixture/request :fixture.generic.reply/v1
                    :fixture/protect :fixture.generic.reply/v1}
    :control-schemas {:module/trusted-signal :fixture.generic.signal/v1
                      :module/lifecycle-notification
                      :fixture.generic.lifecycle/v1
                      :module/receipt-delivery :fixture.generic.receipt/v1
                      :module/obligation-timeout
                      :fixture.generic.obligation-timeout/v1}
    :control-reply-schemas
    {:module/trusted-signal :fixture.generic.reply/v1
     :module/lifecycle-notification :fixture.generic.reply/v1
     :module/receipt-delivery :fixture.generic.reply/v1
     :module/obligation-timeout :fixture.generic.reply/v1}
    :event-schemas {:fixture/incremented :fixture.generic.event/v1
                    :fixture/settled :fixture.generic.event/v1}
    :subscriptions #{:generation/revoked}
    :capabilities #{:kernel/intent-request :kernel/borrower-request}
    :handlers common-handlers :migrations migrations}))

(def spec-v1
  (spec 1 :fixture.generic.state/v1 {:value 0 :pending 0} {}))
(def spec-v2
  (spec 2 :fixture.generic.state/v2 {:value 0 :pending 0 :revision 2}
        {[1 2] (descriptor 'ca.jhuo.cordure.module-seam-test/migrate)}))

(def registry
  (module-runtime/host-registry
   {:handlers [#'fixture-decide #'failing-receipt-decide
               #'failing-lifecycle-decide #'unknown-lifecycle-event-decide
               #'fixture-evolve #'failing-receipt-evolve
               #'invalid-receipt-evolve #'fixture-invariants
               #'failing-receipt-invariants
               #'terminal-invariant-violation #'terminal-invariant-throws
               #'fixture-obligations #'fixture-observable #'fixture-migrate
               #'bad-obligations]
    :schemas {:fixture.generic.command/v1 #'command-schema?
              :fixture.generic.event/v1 #'event-schema?
              :fixture.generic.reply/v1 #'reply-schema?
              :fixture.generic.state/v1 #'state-v1-schema?
              :fixture.generic.state/v2 #'state-v2-schema?
              :fixture.generic.signal/v1 #'signal-schema?
              :fixture.generic.lifecycle/v1 #'lifecycle-schema?
              :fixture.generic.receipt/v1 #'receipt-schema?
              :fixture.generic.obligation-timeout/v1
              #'obligation-timeout-schema?}}))

(def host (module-runtime/inert-host registry [spec-v1 spec-v2]))
(def context (checkpoint-schema/runtime-context host [spec-v1 spec-v2]))

(def catalog-id "catalog:sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
(def runtime-id "catalog-runtime:sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
(def generation-id :fixture-generation)
(def activation-id :fixture-activation)
(def grant-id :fixture-grant)

(defn authority-state []
  (-> (kernel/initial-state)
      (assoc-in [:trusted-catalogs catalog-id]
                {:catalog/id catalog-id :module-specs [spec-v1 spec-v2]})
      (assoc-in [:builds :fixture-build]
                {:build/id :fixture-build
                 :catalog-runtime {:catalog-runtime/id runtime-id}})
      (assoc-in [:generations generation-id]
                {:generation/id generation-id :build/id :fixture-build
                 :catalog/id catalog-id :generation/status :active
                 :activation-ids #{activation-id} :fence 3})
      (assoc-in [:activations activation-id]
                {:activation/id activation-id :generation/id generation-id
                 :status :active})
      (assoc-in [:grants grant-id]
                {:grant/id grant-id :generation/id generation-id
                 :activation/id activation-id :catalog/id catalog-id
                 :fence 3 :status :active
                 :domain :production
                 :operations #{:fixture/operation}})))

(defn pin [module-spec]
  {:module/ref (select-keys module-spec module-runtime/module-ref-keys)
   :module/instance-key :primary :catalog/id catalog-id
   :catalog-runtime/id runtime-id :generation/id generation-id
   :activation/id activation-id :grant/id grant-id :fence 3})

(defn apply-decision [state command]
  (let [decision (kernel/decide state command context)]
    [(reduce #(kernel/evolve %1 %2 context) state (:events decision))
     decision]))

(defn error-type [f]
  (:error/type
   (ex-data (try (f) nil
                 (catch clojure.lang.ExceptionInfo error error)))))

(defn installed-fixture-state []
  (let [state (authority-state)
        decision (kernel/decide
                  state (assoc (pin spec-v1) :command/type :module/install)
                  context)]
    [(reduce #(kernel/evolve %1 %2 context) state (:events decision))
     (get-in decision [:reply :module/instance-id])]))

(deftest public-module-command-rejects-all-host-control-operations
  (let [[state instance-id] (installed-fixture-state)]
    (doseq [operation [:module/trusted-signal
                       :module/receipt-delivery
                       :module/lifecycle-notification]]
      (is (= :module/control-command-forbidden
             (error-type
              #(kernel/decide
                state {:command/type :module/command
                       :module/instance-id instance-id
                       :module/command {:module/command-type operation
                                        :module/payload {}}}
                context))))
      (is (= {:value 0 :pending 0}
             (get-in state [:kernel/modules :records instance-id :module/state]))))))

(deftest checkpoint-admission-does-not-reexecute-upgrade-obligation-projectors
  (let [[installed-state source-id] (installed-fixture-state)
        [upgraded-state _]
        (apply-decision
         installed-state
         (assoc (pin spec-v2)
                :command/type :module/upgrade
                :module/instance-id source-id))
        upgraded-state
        (assoc upgraded-state
               :journal/offset 1
               :kernel/root
               (checkpoint-schema/advance-state-root
                (kernel/state-root installed-state) :upgrade-test-batch 1))
        forged-history-state
        (update-in upgraded-state
                   [:kernel/modules :records source-id :module/state :value]
                   inc)
        calls (atom 0)]
    (with-redefs [fixture-obligations
                  (fn [_local-state _authority-view]
                    (swap! calls inc)
                    (throw (ex-info "checkpoint must not execute projector"
                                    {:error/type :fixture/projector-called})))]
      (is (= upgraded-state
             (checkpoint-schema/assert-state-for-schema!
              context checkpoint-schema/current-schema-version
              upgraded-state)))
      (is (zero? @calls)))
    (is (= :module/history-root
           (error-type
            #(checkpoint-schema/assert-state-for-schema!
              context checkpoint-schema/current-schema-version
              forged-history-state))))))

(deftest lifecycle-subscription-alphabet-is-a-frozen-core-allowlist
  (is (= #{:generation/activated :generation/draining :generation/failed
           :generation/released :generation/retained :generation/revoked}
         kernel-event-types/lifecycle-subscription-types))
  (is (every? kernel/event-types
              kernel-event-types/lifecycle-subscription-types))
  (doseq [subscription [:bogus/not-a-core-event
                        :receipt/recorded
                        :module/emitted]]
    (is (= :module/subscription-unknown
           (error-type
            #(module-runtime/with-module-spec-id
              (assoc spec-v1 :subscriptions #{subscription})))))))

(deftest generic-module-state-command-event-upgrade-loop
  (let [state0 (authority-state)
        install-command (assoc (pin spec-v1) :command/type :module/install)
        [state1 installed] (apply-decision state0 install-command)
        instance-id (get-in installed [:reply :module/instance-id])
        routed-command {:command/type :module/command
                        :module/instance-id instance-id
                        :module/command
                        {:module/command-type :fixture/increment
                         :module/payload {:amount 3}}}
        [state2 routed] (apply-decision state1 routed-command)
        upgrade-command (merge (pin spec-v2)
                               {:command/type :module/upgrade
                                :module/instance-id instance-id})
        [state3 upgraded] (apply-decision state2 upgrade-command)
        upgraded-id (get-in upgraded [:reply :module/instance-id])
        [state4 _] (apply-decision
                    state3 {:command/type :module/command
                            :module/instance-id upgraded-id
                            :module/command
                            {:module/command-type :fixture/settle
                             :module/payload {:amount 3}}})
        [state5 retired] (apply-decision
                          state4 {:command/type :module/retire
                                  :module/instance-id upgraded-id
                                  :reason :fixture-complete})]
    (is (= :active (get-in state1 [:kernel/modules :records instance-id
                                    :module/status])))
    (is (= {:value 3} (:reply routed)))
    (is (= {:value 3 :pending 3}
           (get-in state2 [:kernel/modules :records instance-id :module/state])))
    (is (= :retired (get-in state3 [:kernel/modules :records instance-id
                                     :module/status])))
    (is (= {:value 3 :pending 3 :revision 2}
           (get-in state3 [:kernel/modules :records upgraded-id :module/state])))
    (is (= :retired (get-in state5 [:kernel/modules :records upgraded-id
                                     :module/status])))
    (is (= :retired (get-in retired [:reply :module/status])))))

(deftest routing-fails-before-any-state-transition
  (let [state (authority-state)
        install (assoc (pin spec-v1) :command/type :module/install)]
    (testing "spec and exact envelope failures are closed"
      (is (= :module/spec-missing
             (error-type #(kernel/decide
                           state (assoc-in install [:module/ref :module/version] 9)
                           context))))
      (is (= :module/install-command-grammar
             (error-type #(kernel/decide
                           state (assoc install :extra/key true) context)))))))

(deftest platform-allowlist-and-core-authority-mediate-every-request
  (let [allowed-context
        (checkpoint-schema/runtime-context
         host [spec-v1 spec-v2] #{:kernel/intent-request})
        state0 (authority-state)
        install (assoc (pin spec-v1) :command/type :module/install)
        install-decision (kernel/decide state0 install allowed-context)
        state1 (reduce #(kernel/evolve %1 %2 allowed-context)
                       state0 (:events install-decision))
        instance-id (get-in install-decision [:reply :module/instance-id])
        command {:command/type :module/command
                 :module/instance-id instance-id
                 :module/command {:module/command-type :fixture/request
                                  :module/payload {:amount 2}}}
        decision (kernel/decide state1 command allowed-context)
        intent (get-in (first (:events decision)) [:intent])]
    (is (= :intent/created (get-in decision [:events 0 :event/type])))
    (is (= [:module instance-id] (:parent-borrower/id intent)))
    (is (= :fixture/operation (:operation intent)))
    (is (= {:module/instance-id instance-id
            :module/spec-id (:module/spec-id spec-v1)
            :module/version 1
            :correlation/key :fixture/request}
           (:module/correlation intent)))
    (is (= :module/capability-denied
           (error-type #(kernel/decide state1 command context))))
    (let [both-context
          (checkpoint-schema/runtime-context
           host [spec-v1 spec-v2]
           #{:kernel/intent-request :kernel/borrower-request})
          borrower-decision
          (kernel/decide
           state1 {:command/type :module/command
                   :module/instance-id instance-id
                   :module/command {:module/command-type :fixture/protect
                                    :module/payload {:amount 1}}}
           both-context)]
      (is (= :module/borrower-updated
             (get-in borrower-decision [:events 0 :event/type]))))))

(deftest lifecycle-notification-is-an-explicit-bounded-event
  (let [state0 (authority-state)
        install (assoc (pin spec-v1) :command/type :module/install)
        install-decision (kernel/decide state0 install context)
        state1 (reduce #(kernel/evolve %1 %2 context)
                       state0 (:events install-decision))
        instance-id (get-in install-decision [:reply :module/instance-id])
        decision (kernel/decide
                  state1 {:command/type :generation/revoke
                          :generation/id generation-id :reason :fixture}
                  context)
        state2 (reduce #(kernel/evolve %1 %2 context)
                       state1 (:events decision))]
    (is (= [:generation/revoked :module/emitted]
           (mapv :event/type (:events decision))))
    (is (= {:value 1 :pending 1}
           (get-in state2 [:kernel/modules :records instance-id :module/state])))))

(deftest revoked-module-obligation-has-an-executable-manual-exit
  (let [[state1 instance-id] (installed-fixture-state)
        [state2 _]
        (apply-decision
         state1 {:command/type :module/command
                 :module/instance-id instance-id
                 :module/command {:module/command-type :fixture/increment
                                  :module/payload {:amount 1}}})
        [state3 _]
        (apply-decision state2 {:command/type :generation/revoke
                                :generation/id generation-id
                                :reason :fixture-revoke})
        timeout-command (first (filter #(= :module (:kind %))
                                       (progress/timeout-commands
                                        state3 100 context)))
        timeout-decision (kernel/decide state3 timeout-command context)
        state4 (reduce #(kernel/evolve %1 %2 context)
                       state3 (:events timeout-decision))]
    (is (= :module/authority-invalid
           (error-type
            #(kernel/decide
              state3 {:command/type :module/command
                      :module/instance-id instance-id
                      :module/command {:module/command-type :fixture/settle
                                       :module/payload {:amount 2}}}
              context))))
    (is (= {:command/type :progress/timeout
            :kind :module
            :id [instance-id :fixture/settle]
            :now 100}
           timeout-command))
    (is (= :manual-reconciliation
           (get-in timeout-decision [:reply :status])))
    (is (= :active
           (get-in state4 [:kernel/modules :records instance-id :module/status])))
    (is (zero? (get-in state4 [:kernel/modules :records instance-id :module/state
                               :pending])))
    (is (empty? (filter #(= :module (:kind %))
                        (progress/pending-obligations state4 context))))
    (is (= state4 (progress/assert-finite-exits! state4 context)))))

(deftest late-receipt-follows-historical-kernel-derived-correlation
  (let [allowed-context
        (checkpoint-schema/runtime-context
         host [spec-v1 spec-v2] #{:kernel/intent-request})
        state0 (authority-state)
        install-decision
        (kernel/decide state0
                       (assoc (pin spec-v1) :command/type :module/install)
                       allowed-context)
        state1 (reduce #(kernel/evolve %1 %2 allowed-context)
                       state0 (:events install-decision))
        instance-id (get-in install-decision [:reply :module/instance-id])
        request-decision
        (kernel/decide
         state1 {:command/type :module/command
                 :module/instance-id instance-id
                 :module/command {:module/command-type :fixture/request
                                  :module/payload {:amount 1}}}
         allowed-context)
        state2 (reduce #(kernel/evolve %1 %2 allowed-context)
                       state1 (:events request-decision))
        intent (first (vals (:intents state2)))
        dispatch-decision
        (kernel/decide state2 {:command/type :intent/dispatch
                               :intent/id (:intent/id intent)}
                       allowed-context)
        state-after-dispatch
        (reduce #(kernel/evolve %1 %2 allowed-context)
                state2 (:events dispatch-decision))
        revoke-decision
        (kernel/decide state-after-dispatch
                       {:command/type :generation/revoke
                        :generation/id generation-id
                        :reason :fixture-revoke}
                       allowed-context)
        state-after-revoke
        (reduce #(kernel/evolve %1 %2 allowed-context)
                state-after-dispatch (:events revoke-decision))
        receipt (canonical/with-content-id
                 :receipt :receipt/id
                 {:intent/id (:intent/id intent)
                  :operation/id (:operation/id intent)
                  :status :failed :error {:reason :fixture}})
        receipt-decision
        (kernel/decide state-after-revoke
                       {:command/type :receipt/record
                        :receipt receipt
                        :receipt/trusted-boundary? true}
                       allowed-context)
        state3 (reduce #(kernel/evolve %1 %2 allowed-context)
                       state-after-revoke (:events receipt-decision))]
    (is (= [:receipt/recorded :module/emitted]
           (mapv :event/type (:events receipt-decision))))
    (is (= receipt (get-in state3 [:receipts (:receipt/id receipt)])))
    (is (= {:value 2 :pending 2}
           (get-in state3 [:kernel/modules :records instance-id :module/state])))))

(deftest upgrade-atomically-transfers-module-borrower-holdings
  (let [[state1 instance-id] (installed-fixture-state)
        state-with-holdings
        (-> state1
            (assoc-in [:borrowers [:module instance-id] :lease-ids]
                      #{:fixture-lease})
            (assoc-in [:borrowers [:module instance-id] :root-ids]
                      #{:fixture-root}))
        before-pins (kernel/root-pin-counts state-with-holdings)
        upgrade-command (merge (pin spec-v2)
                               {:command/type :module/upgrade
                                :module/instance-id instance-id})
        [state2 decision] (apply-decision state-with-holdings upgrade-command)
        upgraded-id (get-in decision [:reply :module/instance-id])]
    (is (= :released
           (get-in state2 [:borrowers [:module instance-id] :status])))
    (is (= {:lease-ids #{:fixture-lease} :root-ids #{:fixture-root}}
           (select-keys (get-in state2 [:borrowers [:module upgraded-id]])
                        [:lease-ids :root-ids])))
    (is (= before-pins (kernel/root-pin-counts state2)))))

(deftest module-projections-cannot-be-silently-skipped-or-unbounded
  (let [state0 (authority-state)
        install-decision
        (kernel/decide state0
                       (assoc (pin spec-v1) :command/type :module/install)
                       context)
        state1 (reduce #(kernel/evolve %1 %2 context)
                       state0 (:events install-decision))
        instance-id (get-in install-decision [:reply :module/instance-id])
        increment (kernel/decide
                   state1 {:command/type :module/command
                           :module/instance-id instance-id
                           :module/command
                           {:module/command-type :fixture/increment
                            :module/payload {:amount 1}}}
                   context)
        state2 (reduce #(kernel/evolve %1 %2 context)
                       state1 (:events increment))]
    (is (= :module/runtime-required
           (error-type #(equivalence/kernel-observable state2))))
    (let [bad-spec
          (module-runtime/with-module-spec-id
           (assoc-in spec-v1 [:handlers :obligations]
                     (descriptor
                      'ca.jhuo.cordure.module-seam-test/bad-obligations)))
          bad-host (module-runtime/inert-host registry [bad-spec])
          bad-context (checkpoint-schema/runtime-context bad-host [bad-spec])
          bad-state0 (assoc-in (authority-state)
                               [:trusted-catalogs catalog-id :module-specs]
                               [bad-spec])
          bad-install
          (kernel/decide bad-state0
                         (assoc (pin bad-spec) :command/type :module/install)
                         bad-context)
          bad-state1 (reduce #(kernel/evolve %1 %2 bad-context)
                             bad-state0 (:events bad-install))]
      (is (= :module/obligation-grammar
             (error-type #(progress/pending-obligations
                           bad-state1 bad-context)))))))

(defn module-catalog
  ([] (module-catalog [spec-v1 spec-v2]))
  ([module-specs]
   (let [semantic {:compiler/version 1 :symbols {} :candidate-policies {}
                   :adapter-contracts {} :recovery-handlers {}
                   :module-specs module-specs}]
     (assoc semantic :catalog/id (canonical/content-id :catalog semantic)))))

(defn submit! [runtime command request-key]
  (coordinator/submit-command! runtime command request-key))

(def ^:private submit-command-core!
  (ns-resolve 'ca.jhuo.cordure.coordinator 'submit-command-core!))

(defn receipt-notification-runtime [module-spec label]
  (let [log (journal/memory-journal)
        mutation-host (module-runtime/inert-host registry [module-spec])
        mutation-context
        (checkpoint-schema/runtime-context
         mutation-host [module-spec] #{:kernel/intent-request})
        catalog (module-catalog [module-spec])
        runtime (coordinator/trusted-coordinator-with-context
                 log [catalog]
                 "ks22-receipt-isolation-authority-secret-2026"
                 mutation-context)
        normalized (program/normalize-program
                    catalog {:definitions {} :wiring {} :resources {}
                             :policies {}})
        build (program/build-artifact
               catalog (program/validate-ir catalog normalized) :sci)
        generation (keyword (str "receipt-isolation-generation-" (name label)))
        activation (keyword (str "receipt-isolation-activation-" (name label)))
        grant (keyword (str "receipt-isolation-grant-" (name label)))
        prefix (str "ks22-receipt-isolation-" (name label))]
    (submit! runtime {:command/type :program/register :program normalized}
             (str prefix "-program"))
    (submit! runtime {:command/type :build/register :build build}
             (str prefix "-build"))
    (submit! runtime
             {:command/type :generation/stage
              :generation {:generation/id generation :build/id (:build/id build)
                           :activation-ids #{activation} :lease-ids #{}}
              :activations [{:activation/id activation
                             :generation/id generation}]}
             (str prefix "-stage"))
    (submit! runtime {:command/type :generation/ready
                      :generation/id generation}
             (str prefix "-ready"))
    (submit! runtime {:command/type :generation/activate
                      :generation/id generation}
             (str prefix "-activate"))
    (submit! runtime
             {:command/type :grant/register
              :grant {:grant/id grant :generation/id generation
                      :activation/id activation :domain :production
                      :fence 1 :operations #{:fixture/operation}}}
             (str prefix "-grant"))
    (let [installed
          (submit! runtime
                   {:command/type :module/install
                    :module/ref (select-keys
                                 module-spec module-runtime/module-ref-keys)
                    :module/instance-key :primary
                    :catalog/id (:catalog/id catalog)
                    :catalog-runtime/id
                    (get-in build [:catalog-runtime :catalog-runtime/id])
                    :generation/id generation :activation/id activation
                    :grant/id grant :fence 1}
                   (str prefix "-install"))
          instance-id (:module/instance-id installed)
          _ (submit! runtime
                     {:command/type :module/command
                      :module/instance-id instance-id
                      :module/command {:module/command-type :fixture/request
                                       :module/payload {:amount 1}}}
                     (str prefix "-request"))
          intent (first (vals (:intents
                               (coordinator/read-kernel-state runtime))))
          receipt (canonical/with-content-id
                   :receipt :receipt/id
                   {:intent/id (:intent/id intent)
                    :operation/id (:operation/id intent)
                    :status :failed :error {:reason label}})]
      {:journal log :runtime runtime :receipt receipt :prefix prefix})))

(deftest all-notification-failures-preserve-exactly-one-durable-receipt
  (doseq [[label handler-kind handler-symbol expected-error]
          [[:decide :decide
            'ca.jhuo.cordure.module-seam-test/failing-receipt-decide
            :fixture/receipt-notification-failed]
           [:evolve :evolve
            'ca.jhuo.cordure.module-seam-test/failing-receipt-evolve
            :fixture/evolve-failed]
           [:state-schema :evolve
            'ca.jhuo.cordure.module-seam-test/invalid-receipt-evolve
            :module/schema-invalid]
           [:invariant :invariants
            'ca.jhuo.cordure.module-seam-test/failing-receipt-invariants
            :module/notification-invariant-failed]]]
    (testing (name label)
      (let [mutation-spec
            (module-runtime/with-module-spec-id
             (-> spec-v1
                 (assoc-in [:handlers handler-kind]
                           (descriptor handler-symbol))))
            {:keys [journal runtime receipt prefix]}
            (receipt-notification-runtime mutation-spec label)
            request-key (str prefix "-receipt")
            command {:command/type :receipt/record
                     :receipt receipt :receipt/trusted-boundary? true}
            before (journal/last-offset journal)
            reply (submit-command-core! runtime command request-key)
            after-first (journal/last-offset journal)
            duplicate-reply (submit-command-core! runtime command request-key)
            after-duplicate (journal/last-offset journal)
            state (coordinator/read-kernel-state runtime)
            events (mapcat :events (journal/read-batches journal before nil))]
        (is (< before after-first))
        (is (= after-first after-duplicate))
        (is (= reply duplicate-reply))
        (is (= [:receipt/recorded :module/notification-failed
                :request/committed]
               (mapv :event/type events)))
        (is (= 1 (count (filter #(= :receipt/recorded (:event/type %))
                                events))))
        (is (= 1 (count (filter #(= :module/notification-failed
                                    (:event/type %))
                                events))))
        (is (= receipt (get-in state [:receipts (:receipt/id receipt)])))
        (is (= #{expected-error}
               (set (map :error/type (vals (:errors state))))))))))

(defn lifecycle-notification-runtime [labeled-specs label]
  (let [module-specs (mapv second labeled-specs)
        log (journal/memory-journal)
        lifecycle-host (module-runtime/inert-host registry module-specs)
        lifecycle-context
        (checkpoint-schema/runtime-context lifecycle-host module-specs)
        catalog (module-catalog module-specs)
        runtime (coordinator/trusted-coordinator-with-context
                 log [catalog]
                 "ks22-lifecycle-isolation-authority-secret-2026"
                 lifecycle-context)
        normalized (program/normalize-program
                    catalog {:definitions {} :wiring {} :resources {}
                             :policies {}})
        build (program/build-artifact
               catalog (program/validate-ir catalog normalized) :sci)
        generation (keyword (str "lifecycle-generation-" (name label)))
        activation (keyword (str "lifecycle-activation-" (name label)))
        grant (keyword (str "lifecycle-grant-" (name label)))
        prefix (str "ks22-lifecycle-isolation-" (name label))]
    (submit! runtime {:command/type :program/register :program normalized}
             (str prefix "-program"))
    (submit! runtime {:command/type :build/register :build build}
             (str prefix "-build"))
    (submit! runtime
             {:command/type :generation/stage
              :generation {:generation/id generation :build/id (:build/id build)
                           :activation-ids #{activation} :lease-ids #{}}
              :activations [{:activation/id activation
                             :generation/id generation}]}
             (str prefix "-stage"))
    (submit! runtime {:command/type :generation/ready
                      :generation/id generation}
             (str prefix "-ready"))
    (submit! runtime {:command/type :generation/activate
                      :generation/id generation}
             (str prefix "-activate"))
    (submit! runtime
             {:command/type :grant/register
              :grant {:grant/id grant :generation/id generation
                      :activation/id activation :domain :production
                      :fence 1 :operations #{:fixture/operation}}}
             (str prefix "-grant"))
    (let [instance-ids
          (into {}
                (map
                 (fn [[instance-label module-spec]]
                   [instance-label
                    (:module/instance-id
                     (submit!
                      runtime
                      {:command/type :module/install
                       :module/ref
                       (select-keys module-spec
                                    module-runtime/module-ref-keys)
                       :module/instance-key instance-label
                       :catalog/id (:catalog/id catalog)
                       :catalog-runtime/id
                       (get-in build [:catalog-runtime :catalog-runtime/id])
                       :generation/id generation :activation/id activation
                       :grant/id grant :fence 1}
                      (str prefix "-install-" (name instance-label))))])
                 labeled-specs))]
      {:journal log :runtime runtime :context lifecycle-context
       :generation/id generation :instance-ids instance-ids :prefix prefix})))

(deftest lifecycle-failures-cannot-veto-core-revoke
  (doseq [[label handler-kind handler-symbol expected-error]
          [[:decide :decide
            'ca.jhuo.cordure.module-seam-test/failing-lifecycle-decide
            :fixture/lifecycle-notification-failed]
           [:unknown-event :decide
            'ca.jhuo.cordure.module-seam-test/unknown-lifecycle-event-decide
            :module/event-unknown]
           [:evolve :evolve
            'ca.jhuo.cordure.module-seam-test/failing-receipt-evolve
            :fixture/evolve-failed]
           [:state-schema :evolve
            'ca.jhuo.cordure.module-seam-test/invalid-receipt-evolve
            :module/schema-invalid]
           [:invariant :invariants
            'ca.jhuo.cordure.module-seam-test/failing-receipt-invariants
            :module/notification-invariant-failed]]]
    (testing (name label)
      (let [mutation-spec
            (module-runtime/with-module-spec-id
             (-> (cond-> spec-v1
                   (not= :invariant label)
                   (assoc :initial-state {:value 1 :pending 1}))
                 (assoc-in [:handlers handler-kind]
                           (descriptor handler-symbol))))
            {:keys [journal runtime context instance-ids prefix]
             generation :generation/id}
            (lifecycle-notification-runtime [[:failing mutation-spec]] label)
            instance-id (:failing instance-ids)
            request-key (str prefix "-revoke")
            command {:command/type :generation/revoke
                     :generation/id generation :reason label}
            before (journal/last-offset journal)
            reply (submit! runtime command request-key)
            after-first (journal/last-offset journal)
            duplicate-reply (submit! runtime command request-key)
            after-duplicate (journal/last-offset journal)
            state (coordinator/read-kernel-state runtime)
            events (mapcat :events (journal/read-batches journal before nil))]
        (is (< before after-first))
        (is (= after-first after-duplicate))
        (is (= reply duplicate-reply))
        (is (= [:generation/revoked :module/notification-failed
                :request/committed]
               (mapv :event/type events)))
        (is (= :revoked
               (get-in state [:generations generation :generation/status])))
        (is (= :manual-reconciliation
               (get-in state [:kernel/modules :records instance-id :module/status])))
        (is (= :live
               (get-in state [:borrowers [:module instance-id] :status])))
        (if (= :invariant label)
          (is (empty? (filter #(= :module (:kind %))
                              (progress/pending-obligations state context))))
          (do
            (is (= [[instance-id :fixture/settle]]
                   (mapv :id
                         (filter #(= :module (:kind %))
                                 (progress/pending-obligations state context)))))
            (is (false? (progress/quiescent? state context)))))
        (is (kernel/valid-state? state context))
        (is (= state (progress/assert-finite-exits! state context)))
        (is (= #{expected-error}
               (set (map :error/type (vals (:errors state))))))
        (is (= state (coordinator/restore-state-with-context
                      journal context)))))))

(deftest quarantined-invariant-projections-cannot-veto-core-admission
  (doseq [[label invariant-handler]
          [[:returns-violation
            'ca.jhuo.cordure.module-seam-test/terminal-invariant-violation]
           [:throws
            'ca.jhuo.cordure.module-seam-test/terminal-invariant-throws]]]
    (testing (name label)
      (let [mutation-spec
            (module-runtime/with-module-spec-id
             (-> spec-v1
                 (assoc :initial-state {:value 1 :pending 1})
                 (assoc-in [:handlers :decide]
                           (descriptor
                            'ca.jhuo.cordure.module-seam-test/failing-lifecycle-decide))
                 (assoc-in [:handlers :invariants]
                           (descriptor invariant-handler))))
            {:keys [journal runtime context instance-ids prefix]
             generation :generation/id}
            (lifecycle-notification-runtime
             [[:quarantined mutation-spec]] label)
            instance-id (:quarantined instance-ids)
            revoke-key (str prefix "-revoke")
            revoke-command {:command/type :generation/revoke
                            :generation/id generation :reason label}
            before (journal/last-offset journal)
            revoke-reply (submit! runtime revoke-command revoke-key)
            after-revoke (journal/last-offset journal)
            duplicate-revoke-reply
            (submit! runtime revoke-command revoke-key)
            after-duplicate-revoke (journal/last-offset journal)
            audit-key (str prefix "-audit")
            audit-command {:command/type :audit/record
                           :record {:audit/type :fixture/post-quarantine
                                    :mutation label}}
            audit-reply (submit! runtime audit-command audit-key)
            after-audit (journal/last-offset journal)
            duplicate-audit-reply (submit! runtime audit-command audit-key)
            state (coordinator/read-kernel-state runtime)
            events (mapcat :events
                           (journal/read-batches journal before nil))]
        (is (< before after-revoke after-audit))
        (is (= after-revoke after-duplicate-revoke))
        (is (= after-audit (journal/last-offset journal)))
        (is (= revoke-reply duplicate-revoke-reply))
        (is (= audit-reply duplicate-audit-reply))
        (is (= 1 (count (filter #(= :generation/revoked (:event/type %))
                                events))))
        (is (= 1 (count (filter #(= :audit/recorded (:event/type %))
                                events))))
        (is (= :revoked
               (get-in state [:generations generation :generation/status])))
        (is (= :manual-reconciliation
               (get-in state [:kernel/modules :records instance-id :module/status])))
        (is (= :live
               (get-in state [:borrowers [:module instance-id] :status])))
        (is (= [[instance-id :fixture/settle]]
               (mapv :id
                     (filter #(= :module (:kind %))
                             (progress/pending-obligations state context)))))
        (is (false? (progress/quiescent? state context)))
        (is (kernel/valid-state? state context))
        (is (= state (coordinator/restore-state-with-context
                      journal context)))))))

(deftest retired-invariant-projections-are-not-executable
  (let [mutation-spec
        (module-runtime/with-module-spec-id
         (assoc-in spec-v1 [:handlers :invariants]
                   (descriptor
                    'ca.jhuo.cordure.module-seam-test/terminal-invariant-throws)))
        {:keys [journal runtime context instance-ids prefix]}
        (lifecycle-notification-runtime
         [[:retiring mutation-spec]] :retired-projection)
        instance-id (:retiring instance-ids)
        retire-key (str prefix "-retire")
        before (journal/last-offset journal)
        retire-reply
        (submit! runtime {:command/type :module/retire
                          :module/instance-id instance-id
                          :reason :fixture-complete}
                 retire-key)
        after-retire (journal/last-offset journal)
        duplicate-reply
        (submit! runtime {:command/type :module/retire
                          :module/instance-id instance-id
                          :reason :fixture-complete}
                 retire-key)
        audit-reply
        (submit! runtime {:command/type :audit/record
                          :record {:audit/type :fixture/post-retire}}
                 (str prefix "-audit"))
        state (coordinator/read-kernel-state runtime)]
    (is (< before after-retire (journal/last-offset journal)))
    (is (= retire-reply duplicate-reply))
    (is (= {:status :recorded} audit-reply))
    (is (= :retired
           (get-in state [:kernel/modules :records instance-id :module/status])))
    (is (= :released
           (get-in state [:borrowers [:module instance-id] :status])))
    (is (kernel/valid-state? state context))
    (is (= state (coordinator/restore-state-with-context journal context)))))

(deftest healthy-active-module-invariants-remain-admission-constraints
  (let [mutation-spec
        (module-runtime/with-module-spec-id
         (assoc-in spec-v1 [:handlers :invariants]
                   (descriptor
                    'ca.jhuo.cordure.module-seam-test/failing-receipt-invariants)))
        {:keys [journal runtime context instance-ids prefix]}
        (lifecycle-notification-runtime
         [[:healthy mutation-spec]] :active-invariant)
        instance-id (:healthy instance-ids)
        before (journal/last-offset journal)
        error
        (try
          (submit! runtime
                   {:command/type :module/command
                    :module/instance-id instance-id
                    :module/command
                    {:module/command-type :fixture/increment
                     :module/payload {:amount 1}}}
                   (str prefix "-invalid-increment"))
          nil
          (catch clojure.lang.ExceptionInfo value value))
        state (coordinator/read-kernel-state runtime)]
    (is (= :kernel/invariant-violation (:error/type (ex-data error))))
    (is (= :fixture/receipt-state-forbidden
           (get-in (ex-data error) [:errors 0 :invariant])))
    (is (= before (journal/last-offset journal)))
    (is (= :active
           (get-in state [:kernel/modules :records instance-id :module/status])))
    (is (= {:value 0 :pending 0}
           (get-in state [:kernel/modules :records instance-id :module/state])))
    (is (kernel/valid-state? state context))))

(deftest one-lifecycle-failure-does-not-block-another-module
  (let [failing-spec
        (module-runtime/with-module-spec-id
         (assoc-in spec-v1 [:handlers :decide]
                   (descriptor
                    'ca.jhuo.cordure.module-seam-test/failing-lifecycle-decide)))
        {:keys [journal runtime context instance-ids prefix]
         generation :generation/id}
        (lifecycle-notification-runtime
         [[:failing failing-spec] [:healthy spec-v1]] :multi-module)
        failing-id (:failing instance-ids)
        healthy-id (:healthy instance-ids)
        request-key (str prefix "-revoke")
        command {:command/type :generation/revoke
                 :generation/id generation :reason :multi-module}
        before (journal/last-offset journal)
        reply (submit! runtime command request-key)
        after-first (journal/last-offset journal)
        duplicate-reply (submit! runtime command request-key)
        state (coordinator/read-kernel-state runtime)
        events (mapcat :events (journal/read-batches journal before nil))
        middle-types (mapv :event/type (butlast (rest events)))
        module-obligations (filter #(= :module (:kind %))
                                   (progress/pending-obligations state context))]
    (is (= :revoked
           (get-in state [:generations generation :generation/status])))
    (is (= :manual-reconciliation
           (get-in state [:kernel/modules :records failing-id :module/status])))
    (is (= :active
           (get-in state [:kernel/modules :records healthy-id :module/status])))
    (is (= {:value 1 :pending 1}
           (get-in state [:kernel/modules :records healthy-id :module/state])))
    (is (= #{:module/notification-failed :module/emitted}
           (set middle-types)))
    (is (= 2 (count middle-types)))
    (is (= #{healthy-id}
           (set (map #(get-in % [:record :module/instance-id])
                     module-obligations))))
    (is (kernel/valid-state? state context))
    (is (= state (progress/assert-finite-exits! state context)))
    (is (= reply duplicate-reply))
    (is (= after-first (journal/last-offset journal)))
    (is (= state (coordinator/restore-state-with-context journal context)))))

(deftest coordinator-persists-and-exactly-replays-the-generic-loop
  (let [log (journal/memory-journal)
        catalog (module-catalog)
        context (checkpoint-schema/runtime-context host [spec-v1 spec-v2])
        runtime (coordinator/trusted-coordinator-with-context
                 log [catalog]
                 "ks22-generic-module-authority-secret-2026" context)
        normalized (program/normalize-program
                    catalog {:definitions {} :wiring {} :resources {}
                             :policies {}})
        build (program/build-artifact
               catalog (program/validate-ir catalog normalized) :sci)
        generation :ks22-generation
        activation :ks22-activation
        grant :ks22-grant
        _ (coordinator/require-progress-contract runtime)]
    (submit! runtime {:command/type :program/register :program normalized}
             "ks22-program")
    (submit! runtime {:command/type :build/register :build build}
             "ks22-build")
    (submit! runtime
             {:command/type :generation/stage
              :generation {:generation/id generation :build/id (:build/id build)
                           :activation-ids #{activation} :lease-ids #{}}
              :activations [{:activation/id activation
                             :generation/id generation}]}
             "ks22-stage")
    (submit! runtime {:command/type :generation/ready
                      :generation/id generation} "ks22-ready")
    (submit! runtime {:command/type :generation/activate
                      :generation/id generation} "ks22-activate")
    (submit! runtime {:command/type :grant/register
                      :grant {:grant/id grant :generation/id generation
                              :activation/id activation :domain :production
                              :fence 1 :operations #{:fixture/operation}}}
             "ks22-grant")
    (let [common-pin {:module/instance-key :primary
                      :catalog/id (:catalog/id catalog)
                      :catalog-runtime/id
                      (get-in build [:catalog-runtime :catalog-runtime/id])
                      :generation/id generation :activation/id activation
                      :grant/id grant :fence 1}
          installed (submit! runtime
                             (merge common-pin
                                    {:command/type :module/install
                                     :module/ref
                                     (select-keys
                                      spec-v1 module-runtime/module-ref-keys)})
                             "ks22-install")
          instance-id (:module/instance-id installed)
          before-control-forgery (journal/last-offset log)
          _ (doseq [[index operation]
                    (map-indexed vector
                                 [:module/trusted-signal
                                  :module/receipt-delivery
                                  :module/lifecycle-notification])]
              (is (= :module/control-command-forbidden
                     (error-type
                      #(submit! runtime
                                {:command/type :module/command
                                 :module/instance-id instance-id
                                 :module/command
                                 {:module/command-type operation
                                  :module/payload {}}}
                                (str "ks22-forged-control-" index)))))
              (is (= before-control-forgery (journal/last-offset log))))
          _ (submit! runtime
                     {:command/type :module/command
                      :module/instance-id instance-id
                      :module/command
                      {:module/command-type :fixture/increment
                       :module/payload {:amount 4}}}
                     "ks22-increment")
          dispatch (dispatcher/dispatcher
                    runtime {} {}
                    "ks22-generic-module-authority-secret-2026")
          signal-subject {:generation/id generation
                          :activation/id activation :fence 1}
          before-forgery (journal/last-offset log)
          _ (is (= :module/signal-trusted-ingress-required
                   (error-type
                    #(submit! runtime
                              {:command/type :module/signal
                               :module/instance-id instance-id
                               :signal/type :fixture/add
                               :signal/subject signal-subject
                               :signal/payload {:amount 2}}
                              "ks22-forged-signal"))))
          _ (is (= before-forgery (journal/last-offset log)))
          _ (dispatcher/deliver-module-signal!
             dispatch instance-id :fixture/add signal-subject {:amount 2}
             "ks22-trusted-signal")
          _ (dispatcher/close-dispatcher! dispatch)
          pending-state (coordinator/read-kernel-state runtime)
          pending-ranking (progress/ranking-tuple pending-state context)
          pending-obligations (progress/pending-obligations
                               pending-state context)
          _ (is (= 1 (count (filter #(= :module (:kind %))
                                    pending-obligations))))
          _ (is (false? (progress/quiescent? pending-state context)))
          _ (is (= {:module/status :active
                    :borrower/holdings {:lease-ids #{} :root-ids #{}}
                    :module/observable {:value 6 :pending 6}}
                   (get-in (equivalence/kernel-observable
                            pending-state context)
                           [:modules instance-id])))
          upgraded (submit! runtime
                            (merge common-pin
                                   {:command/type :module/upgrade
                                    :module/instance-id instance-id
                                    :module/ref
                                    (select-keys
                                     spec-v2 module-runtime/module-ref-keys)})
                            "ks22-upgrade")
          upgraded-id (:module/instance-id upgraded)
          _ (submit! runtime
                     {:command/type :module/command
                      :module/instance-id upgraded-id
                      :module/command
                      {:module/command-type :fixture/settle
                       :module/payload {:amount 6}}}
                     "ks22-settle")
          _ (submit! runtime {:command/type :module/retire
                              :module/instance-id upgraded-id
                              :reason :fixture-complete}
                     "ks22-retire")
          expected (coordinator/read-kernel-state runtime)
          restored (coordinator/restore-state-with-context log context)]
      (is (= expected restored))
      (is (= {:value 6 :pending 0 :revision 2}
             (get-in restored [:kernel/modules :records upgraded-id :module/state])))
      (is (= :retired
             (get-in restored [:kernel/modules :records upgraded-id :module/status])))
      (is (neg? (compare (progress/ranking-tuple restored context)
                         pending-ranking)))
      (is (progress/quiescent? restored context))
      (is (= 4 (count (filter #(= "module" (namespace %))
                              kernel/command-types)))))))
