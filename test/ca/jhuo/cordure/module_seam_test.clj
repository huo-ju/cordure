(ns ca.jhuo.cordure.module-seam-test
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.program :as program]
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

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/decide
        :cordure/registry-version 1}
  fixture-decide [local-state _authority-view command]
  (let [amount (get-in command [:module/payload :amount])
        operation (:module/command-type command)
        event-type (case operation
                     :fixture/increment :fixture/incremented
                     :fixture/settle :fixture/settled)
        next-value (case operation
                     :fixture/increment (+ (:value local-state) amount)
                     :fixture/settle (:value local-state))]
    {:module/events [{:module/event-type event-type
                      :module/payload {:amount amount}}]
     :kernel/requests []
     :reply {:value next-value}}))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/evolve
        :cordure/registry-version 1}
  fixture-evolve [local-state event]
  (let [amount (get-in event [:module/payload :amount])]
    (case (:module/event-type event)
      :fixture/incremented
      (-> local-state (update :value + amount) (update :pending + amount))
      :fixture/settled
      (update local-state :pending #(max 0 (- % amount))))))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/invariants
        :cordure/registry-version 1}
  fixture-invariants [local-state _authority-view]
  (cond-> []
    (> (:pending local-state) (:value local-state))
    (conj {:invariant :fixture/pending-exceeds-value})))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/obligations
        :cordure/registry-version 1}
  fixture-obligations [local-state _authority-view]
  (if (pos? (:pending local-state))
    [{:obligation/id :fixture/settle
      :status :pending :work/remaining (:pending local-state)}]
    []))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/observable
        :cordure/registry-version 1}
  fixture-observable [local-state _authority-view]
  (select-keys local-state [:value :pending :revision]))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-seam-test/migrate
        :cordure/registry-version 1}
  fixture-migrate [local-state]
  (assoc local-state :revision 2))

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
   {:module-spec/schema 1 :module/id :fixture/generic
    :module/version version :state-schema state-schema
    :initial-state initial-state
    :command-schemas {:fixture/increment :fixture.generic.command/v1
                      :fixture/settle :fixture.generic.command/v1}
    :reply-schemas {:fixture/increment :fixture.generic.reply/v1
                    :fixture/settle :fixture.generic.reply/v1}
    :event-schemas {:fixture/incremented :fixture.generic.event/v1
                    :fixture/settled :fixture.generic.event/v1}
    :subscriptions #{} :capabilities #{}
    :handlers common-handlers :migrations migrations}))

(def spec-v1
  (spec 1 :fixture.generic.state/v1 {:value 0 :pending 0} {}))
(def spec-v2
  (spec 2 :fixture.generic.state/v2 {:value 0 :pending 0 :revision 2}
        {[1 2] (descriptor 'ca.jhuo.cordure.module-seam-test/migrate)}))

(def registry
  (module-runtime/host-registry
   {:handlers [#'fixture-decide #'fixture-evolve #'fixture-invariants
               #'fixture-obligations #'fixture-observable #'fixture-migrate]
    :schemas {:fixture.generic.command/v1 #'command-schema?
              :fixture.generic.event/v1 #'event-schema?
              :fixture.generic.reply/v1 #'reply-schema?
              :fixture.generic.state/v1 #'state-v1-schema?
              :fixture.generic.state/v2 #'state-v2-schema?}}))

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
                 :fence 3 :status :active :operations #{}})))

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
        [state4 retired] (apply-decision
                          state3 {:command/type :module/retire
                                  :module/instance-id upgraded-id
                                  :reason :fixture-complete})]
    (is (= :active (get-in state1 [:kernel/modules instance-id
                                    :module/status])))
    (is (= {:value 3} (:reply routed)))
    (is (= {:value 3 :pending 3}
           (get-in state2 [:kernel/modules instance-id :module/state])))
    (is (= :retired (get-in state3 [:kernel/modules instance-id
                                     :module/status])))
    (is (= {:value 3 :pending 3 :revision 2}
           (get-in state3 [:kernel/modules upgraded-id :module/state])))
    (is (= :retired (get-in state4 [:kernel/modules upgraded-id
                                     :module/status])))
    (is (= :retired (get-in retired [:reply :module/status])))))

(deftest routing-fails-before-any-state-transition
  (let [state (authority-state)
        install (assoc (pin spec-v1) :command/type :module/install)]
    (testing "runtime, spec and exact envelope failures are closed"
      (is (= :module/runtime-required
             (error-type #(kernel/decide state install nil))))
      (is (= :module/spec-missing
             (error-type #(kernel/decide
                           state (assoc-in install [:module/ref :module/version] 9)
                           context))))
      (is (= :module/install-command-grammar
             (error-type #(kernel/decide
                           state (assoc install :extra/key true) context)))))))

(defn module-catalog []
  (let [semantic {:compiler/version 1 :symbols {} :candidate-policies {}
                  :adapter-contracts {} :recovery-handlers {}
                  :module-specs [spec-v1 spec-v2]}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(defn submit! [runtime command request-key]
  (coordinator/submit-command! runtime command request-key))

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
        grant :ks22-grant]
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
          _ (submit! runtime
                     {:command/type :module/command
                      :module/instance-id instance-id
                      :module/command
                      {:module/command-type :fixture/increment
                       :module/payload {:amount 4}}}
                     "ks22-increment")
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
                       :module/payload {:amount 4}}}
                     "ks22-settle")
          _ (submit! runtime {:command/type :module/retire
                              :module/instance-id upgraded-id
                              :reason :fixture-complete}
                     "ks22-retire")
          expected (coordinator/read-kernel-state runtime)
          restored (coordinator/restore-state-with-context log context)]
      (is (= expected restored))
      (is (= {:value 4 :pending 0 :revision 2}
             (get-in restored [:kernel/modules upgraded-id :module/state])))
      (is (= :retired
             (get-in restored [:kernel/modules upgraded-id :module/status])))
      (is (= 4 (count (filter #(= "module" (namespace %))
                              kernel/command-types)))))))
