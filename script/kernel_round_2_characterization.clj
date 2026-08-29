(require '[ca.jhuo.cordure.canonical :as canonical]
         '[ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
         '[ca.jhuo.cordure.kernel :as kernel])

(def empty-runtime-context (checkpoint-schema/empty-runtime-context))

(def expected-evidence-id
  "kernel-characterization:sha256:ba9f738ac56cf471da6d2a68df9bfb3b5c0ce8fb77ee1d4081a14da4c1bcc1cd")

(defn exception-data [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo error
      (ex-data error))))

(defn decision-snapshot [state command]
  (let [{:keys [events reply]}
        (kernel/decide state command empty-runtime-context)
        replayed (reduce #(kernel/evolve %1 %2 empty-runtime-context)
                         state events)]
    {:command command
     :events events
     :reply reply
     :replay/state-root (kernel/state-root replayed)
     :replayed replayed}))

(def authority-state
  (-> (kernel/initial-state)
      (assoc :active-generation :characterization-generation)
      (assoc-in [:generations :characterization-generation]
                {:generation/id :characterization-generation
                 :generation/status :active
                 :activation-ids #{:characterization-activation}
                 :lease-ids #{}
                 :state-roots {}
                 :fence 7
                 :catalog/id :characterization-catalog
                 :binding-snapshot {:binding/version 1}})
      (assoc-in [:activations :characterization-activation]
                {:activation/id :characterization-activation
                 :generation/id :characterization-generation
                 :status :active})))

(def broker-command
  {:command/type :broker/publish-route
   :broker/id :characterization-broker
   :expected-revision/id nil
   :route {:generation/id :characterization-generation
           :activation/id :characterization-activation
           :routes {}}})

(def run-command
  {:command/type :run/begin
   :run/id :characterization-run
   :lease-ids #{}
   :root-ids #{}
   :deadline 10
   :timeout-policy :cancel})

(let [broker (decision-snapshot authority-state broker-command)
      broker-state (:replayed broker)
      run (decision-snapshot authority-state run-command)
      run-state (:replayed run)
      issued (decision-snapshot
              run-state
              {:command/type :command/issue
               :run/id :characterization-run
               :command {:command/id :characterization-command
                         :command/type :characterization/noop
                         :lease-ids #{}
                         :root-ids #{}}})
      command-state (:replayed issued)
      completed (decision-snapshot
                 command-state
                 {:command/type :command/complete
                  :command/id :characterization-command
                  :result {:value :characterized}})
      completed-state (:replayed completed)
      stream (decision-snapshot
              run-state
              {:command/type :stream/open
               :run/id :characterization-run
               :stream {:stream/id :characterization-stream
                        :lease-ids #{}
                        :root-ids #{}}})
      timeout (decision-snapshot
               run-state
               {:command/type :progress/timeout
                :kind :run :id :characterization-run :now 10})
      semantic
      {:evidence/type :kernel-round-2-characterization
       :baseline/commit "6ffd6792a112f9e934e2a7cf7c2bc88ba691704d"
       :snapshots
       {:broker (-> broker
                    (dissoc :replayed)
                    (assoc :rejection/ex-data
                           (exception-data
                            #(kernel/decide broker-state broker-command empty-runtime-context))))
        :run (-> run
                 (dissoc :replayed)
                 (assoc :rejection/ex-data
                        (exception-data
                         #(kernel/decide run-state run-command empty-runtime-context))))
        :command (-> completed
                     (dissoc :replayed)
                     (assoc :issue/events (:events issued)
                            :issue/reply (:reply issued)
                            :issue-replay/state-root
                            (kernel/state-root command-state)
                            :rejection/ex-data
                            (exception-data
                             #(kernel/decide
                               completed-state
                               {:command/type :command/result-delivered
                                :command/id :characterization-command
                                :delivery/id :forged
                                :receipt/id :forged} empty-runtime-context))))
        :stream (dissoc stream :replayed)
        :progress-timeout
        (-> timeout
            (dissoc :replayed)
            (assoc :rejection/ex-data
                   (exception-data
                    #(kernel/decide
                      run-state
                      {:command/type :progress/timeout
                       :kind :run :id :characterization-run :now 9} empty-runtime-context))))}}
      report (canonical/with-content-id :kernel-characterization
                                        :evidence/id semantic)]
  (prn report)
  (when (and expected-evidence-id
             (not= expected-evidence-id (:evidence/id report)))
    (binding [*out* *err*]
      (prn {:error "Kernel round-2 characterization drift"
            :expected expected-evidence-id
            :actual (:evidence/id report)}))
    (System/exit 2)))

(shutdown-agents)
