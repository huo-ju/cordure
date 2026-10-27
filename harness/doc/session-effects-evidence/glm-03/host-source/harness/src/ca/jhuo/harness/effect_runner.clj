(ns ca.jhuo.harness.effect-runner
  "Durable serial composition of authorized seed adapters. Worker steps do no I/O."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.effect-tool :as effect-tool]
            [ca.jhuo.harness.effects :as effects]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.worker :as worker]))

(defn- hook! [options context stage data]
  (when-let [fault (:fault options)] (fault stage))
  (when-let [hook (:effect-hook context)] (hook stage data)))

(defn- nested [parent event]
  (assoc event :parent-command/id (:command/id parent)
         :event/type (case (:event/type event)
                       :tool/requested :effect/requested
                       :tool/result :effect/result
                       :tool/failed :effect/failed)))

(defn- execute-step! [{:keys [store] :as options} parent command context step]
  (let [session-id (get-in context [:state :session/id])
        bundle (:bundle context)
        data {:parent parent :command command :step step}
        _ (store/record-event! store session-id (nested parent (protocol/requested-event command)))
        result
        (try
          (hook! options context :effect-before-execute data)
          (driver/execute-command! bundle command (assoc context :request/id (:request/id command)))
          (catch Exception e
            ;; A test hook throwing is a known failure, not a process crash.
            (store/record-event! store session-id (nested parent (protocol/failed-event command e)))
            (throw e)))]
    (try
      (hook! options context :effect-after-execute (assoc data :result result))
      (:result result)
      (finally
        ;; An actual process halt here leaves a running row for reconciliation.
        ;; Ordinary exceptions still settle the already-known outcome.
        (store/record-event! store session-id (nested parent result))))))

(defn invoke! [{:keys [store worker config] :as options} package-id contract parent context]
  (let [session-id (get-in context [:state :session/id])
        bundle (:bundle context)
        step-limit (get-in context [:limits :max-effect-steps] (:max-effect-steps contracts/limits))]
    (when-not (and (pos-int? step-limit) (<= step-limit (:max-effect-steps contracts/limits)))
      (throw (ex-info "Invalid effect step limit" {:error/type :effect/limit})))
    (effects/authorize! config bundle (:effects contract))
    (loop [step 0 results []]
      (let [decision-id (str (:command/id parent) "/decision/" step)
            decision
            (if-let [old (store/event store session-id decision-id)]
              (:decision old)
              (do
                (driver/check-context! context)
                (let [value (:value (worker/invoke! worker store package-id
                                                    {:input (:tool/input parent) :results results}
                                                    (assoc context :request/id (str (:request/id parent) "/step/" step))))
                      event {:event/id decision-id :event/type :effect/decision
                             :parent-command/id (:command/id parent) :step step :decision value}]
                  (store/append-event! store session-id event)
                  (hook! options context :effect-after-decision {:parent parent :step step :decision value})
                  value)))
            _ (effect-tool/decision! contract decision)]
        (if (= "done" (:type decision))
          (:output decision)
          (let [_ (when (>= step step-limit)
                    (throw (ex-info "Effect step limit reached" {:error/type :effect/step-limit})))
                tool (:tool decision)
                _ (effects/authorize! config bundle [tool])
                id (str (:command/id parent) "/effect/" step)
                old (store/command store id)
                result
                (if (= :settled (:status old))
                  (get-in old [:result :result])
                  (let [command
                        (if old
                          (do
                            (when-not (and (= :interrupted (:status old))
                                           (= (:command/id parent) (get-in old [:command :parent-command/id])))
                              (throw (ex-info "Effect is still running" {:error/type :effect/in-flight})))
                            ;; Keep prepared data, including expected file versions and exec IDs.
                            (let [attempt (inc (:attempt old))]
                              (assoc (:command old) :attempt attempt :request/id (str id "/" attempt))))
                          (do
                            (driver/check-context! context)
                            (driver/prepare-command bundle
                                                    {:command/type :tool/invoke :command/id id :request/id (str id "/1")
                                                     :parent-command/id (:command/id parent) :call/id id :attempt 1
                                                     :tool tool :arguments (:arguments decision)
                                                     :bundle-id (:bundle-id parent) :turn/id (:turn/id parent)
                                                     :task/id (:task/id parent)} context)))]
                    (execute-step! options parent command context step)))]
            (when (= "unknown" (:status result))
              (throw (ex-info "Effect outcome is unknown; inspect before starting another workflow"
                              {:error/type :effect/unknown :effect/step step :effect/tool tool :effect/receipt result})))
            (when (= :workspace/instructions-required (get-in result [:error :code]))
              (throw (ex-info "Project instructions must reach the agent before writing"
                              (assoc (get-in result [:error :details]) :error/type :workspace/instructions-required))))
            (recur (inc step) (conj results {:tool tool :arguments (:arguments decision) :result result}))))))))
