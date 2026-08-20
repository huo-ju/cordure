(ns ca.jhuo.cordure.examples
  "Executable Phase 9 case studies built from the production primitives."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.fold :as fold]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.proposal :as proposal]
            [ca.jhuo.cordure.provider :as provider]
            [ca.jhuo.cordure.reducer :as reducer]
            [ca.jhuo.cordure.root :as root]
            [ca.jhuo.cordure.sandbox :as sandbox]))

(def ^:private example-bootstrap-secret
  "cordure-example-bootstrap-authority-v0.3")

(defn- boot-runtime [catalog program-form]
  (let [normalized (program/normalize-program catalog program-form)
        ir (program/validate-ir catalog normalized)
        build (program/build-artifact catalog ir :jvm)
        runtime (coordinator/trusted-coordinator (journal/memory-journal)
                                                 [catalog]
                                                 example-bootstrap-secret)]
    (coordinator/submit-command! runtime {:command/type :program/register
                                          :program normalized} "example-program")
    (coordinator/submit-command! runtime {:command/type :build/register :build build}
                                 "example-build")
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :example-lease :lease/type :stable
                      :adapter :mock :owner-generations #{}}}
     "example-lease")
    {:runtime runtime :program normalized :build build}))

(defn- stage! [runtime build generation-id activation-id roots prefix]
  (lifecycle/stage-generation!
   runtime (merge {:generation/id generation-id :build/id (:build/id build)
                   :program/id (:program/id build)
                   :activation-ids #{activation-id} :lease-ids #{:example-lease}}
                  roots)
   [{:activation/id activation-id :generation/id generation-id :kind :entrypoint}]
   prefix))

(defn cordis-like-service-graph []
  (let [contract {:interface/id [:case :model] :interface/version 1}
        definitions {:model-a {:provides {:model contract}}
                     :planner {:requires {:model contract}}}
        bindings (provider/compile-bindings definitions {:planner/model :model-a})
        before (provider/broker-root {:model-a {:endpoint :a :weight 1}})
        during (provider/update-broker before :add :model-b {:endpoint :b :weight 1})
        after (provider/update-broker during :remove :model-a nil)]
    {:bindings bindings :before before :during during :after after
     :selected (provider/select-route after :run-1)}))

(defn koishi-like-plugin-system []
  (let [contracts {:commands {:fold :unique-map :identity :command/id}
                   :middleware {:fold :ordered-vector}}
        contributions
        [{:contribution/id :help :contribution/owner :core
          :target :commands :value {:command/id :help}}
         {:contribution/id :search :contribution/owner :search-plugin
          :target :commands :value {:command/id :search}}
         {:contribution/id :auth :contribution/owner :auth-plugin
          :target :middleware :value :auth :before #{:handler}}
         {:contribution/id :handler :contribution/owner :core
          :target :middleware :value :handler}]
        installed (fold/full-refold contracts contributions)
        disabled (fold/remove-owner installed contracts :search-plugin)]
    {:installed installed :disabled disabled}))

(defn agent-harness-evolution [catalog base-form]
  (let [base (program/normalize-program catalog base-form)
        path [:definitions :planner :handler]
        old (get-in base path)
        patch {:op :replace :path path :expected-hash (canonical/sha256 old)
               :value '(fn [state coeffects event]
                         {:state (assoc state :last event)
                          :facts [] :commands [] :outbox []})}
        result (proposal/apply-proposal
                catalog base {:proposal/id :agent-change :base-program (:program/id base)
                              :patch [patch]})
        initial (root/make-root :application-state :agent/v1 {})
        step (fn [state _ event]
               {:state (assoc state :last event) :facts [] :commands [] :outbox []})
        run (reducer/reduce-event initial step {} {:message "hello"})]
    {:base base :proposal result :run run}))

(defn cordis-like-live-upgrade
  "Full Generation/Run version-pinning case for a Stable Broker provider change."
  [catalog program-form]
  (let [{:keys [runtime build]} (boot-runtime catalog program-form)
        route-v1 (provider/broker-root {:model-a {:endpoint :a :weight 1}})
        route-v2 (-> route-v1
                     (provider/update-broker :add :model-b {:endpoint :b :weight 1})
                     (provider/update-broker :remove :model-a nil))]
    (stage! runtime build :cordis-g1 :cordis-a1
            {:binding-root (:root/id route-v1)} "cordis-g1")
    (lifecycle/cutover! runtime :cordis-g1 nil "cordis-activate-g1")
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :cordis-old
              :root-ids #{(:root/id route-v1)}} "cordis-old")
    (stage! runtime build :cordis-g2 :cordis-a2
            {:binding-root (:root/id route-v2)} "cordis-g2")
    (lifecycle/cutover! runtime :cordis-g2 nil "cordis-activate-g2")
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :cordis-new
              :root-ids #{(:root/id route-v2)}} "cordis-new")
    (coordinator/submit-command! runtime {:command/type :run/complete
                                          :run/id :cordis-old
                                          :result {:route :model-a}}
                                 "cordis-old-complete")
    (coordinator/submit-command! runtime {:command/type :run/complete
                                          :run/id :cordis-new
                                          :result {:route :model-b}}
                                 "cordis-new-complete")
    (coordinator/submit-command! runtime {:command/type :generation/retain
                                          :generation/id :cordis-g1}
                                 "cordis-g1-retained")
    {:state (coordinator/read-kernel-state runtime)
     :old-route (provider/select-route route-v1 :request)
     :new-route (provider/select-route route-v2 :request)}))

(defn koishi-like-live-upgrade
  "Full Contribution Refold plus atomic Generation cutover case."
  [catalog program-form]
  (let [{:keys [runtime build]} (boot-runtime catalog program-form)
        {:keys [installed disabled]} (koishi-like-plugin-system)]
    (stage! runtime build :koishi-g1 :koishi-a1
            {:fact-root (get-in installed [:target-roots :commands :root/id])}
            "koishi-g1")
    (lifecycle/cutover! runtime :koishi-g1 nil "koishi-activate-g1")
    (coordinator/submit-command! runtime {:command/type :run/begin
                                          :run/id :koishi-old} "koishi-old")
    (stage! runtime build :koishi-g2 :koishi-a2
            {:fact-root (get-in disabled [:target-roots :commands :root/id])}
            "koishi-g2")
    (lifecycle/cutover! runtime :koishi-g2 nil "koishi-activate-g2")
    (coordinator/submit-command! runtime {:command/type :run/complete
                                          :run/id :koishi-old
                                          :result {:plugins :drained}}
                                 "koishi-old-complete")
    (coordinator/submit-command! runtime {:command/type :generation/retain
                                          :generation/id :koishi-g1}
                                 "koishi-g1-retained")
    {:state (coordinator/read-kernel-state runtime)
     :installed installed :disabled disabled}))

(defn agent-harness-live-upgrade
  "Proposal → validation → Candidate Run → atomic activation case."
  [catalog base-form]
  (let [{:keys [runtime program build]} (boot-runtime catalog base-form)
        path [:definitions :planner :handler]
        patch {:op :replace :path path
               :expected-hash (canonical/sha256 (get-in program path))
               :value '(fn [state coeffects event]
                         {:state (assoc state :last event)
                          :facts [] :commands [] :outbox []})}
        proposal-result (proposal/apply-proposal
                         catalog program {:proposal/id :agent-proposal
                                          :base-program (:program/id program)
                                          :patch [patch]})
        candidate (:candidate proposal-result)
        candidate-ir (program/validate-ir catalog candidate)
        candidate-build (program/build-artifact catalog candidate-ir :jvm)
        candidate-output (sandbox/invoke-artifact
                          candidate-build :planner
                          [{} {} {:case :sealed-candidate-execution}] 1000)
        candidate-result {:status :passed
                          :artifact/hash (get-in candidate-build
                                                 [:function-artifacts :planner
                                                  :artifact/hash])
                          :output candidate-output}]
    (coordinator/submit-command! runtime {:command/type :program/register
                                          :program candidate} "agent-candidate-program")
    (coordinator/submit-command! runtime {:command/type :build/register
                                          :build candidate-build}
                                 "agent-candidate-build")
    (stage! runtime build :agent-g1 :agent-a1 {} "agent-g1")
    (lifecycle/cutover! runtime :agent-g1 nil "agent-activate-g1")
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin
                                  :run/id :agent-old-run}
                                 "agent-old-run")
    (stage! runtime candidate-build :agent-g2 :agent-a2 {} "agent-g2")
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :agent-candidate-run
              :generation/id :agent-g2 :domain :candidate} "agent-candidate-run")
    (coordinator/submit-command! runtime {:command/type :run/complete
                                          :run/id :agent-candidate-run
                                          :result candidate-result}
                                 "agent-candidate-complete")
    (lifecycle/cutover! runtime :agent-g2 nil "agent-activate-g2")
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin
                                  :run/id :agent-new-run}
                                 "agent-new-run")
    (coordinator/submit-command! runtime
                                 {:command/type :run/complete
                                  :run/id :agent-old-run
                                  :result {:generation :agent-g1}}
                                 "agent-old-complete")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/retain
                                  :generation/id :agent-g1}
                                 "agent-retain-g1-for-rollback")
    (lifecycle/cutover! runtime :agent-g1 nil "agent-rollback-g1")
    (coordinator/submit-command! runtime
                                 {:command/type :run/complete
                                  :run/id :agent-new-run
                                  :result {:generation :agent-g2}}
                                 "agent-new-complete")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/retain
                                  :generation/id :agent-g2}
                                 "agent-retain-g2-after-rollback")
    ;; Re-publish the already evaluated immutable candidate. No tests or build
    ;; are skipped on this path; rollback merely selected the prior manifest.
    (lifecycle/cutover! runtime :agent-g2 nil "agent-republish-g2")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/retain
                                  :generation/id :agent-g1}
                                 "agent-final-drain-g1")
    {:state (coordinator/read-kernel-state runtime)
     :proposal proposal-result :candidate candidate
     :evaluation candidate-result
     :rollback {:selected :agent-g1 :final :agent-g2}}))
