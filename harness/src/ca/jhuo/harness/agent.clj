(ns ca.jhuo.harness.agent
  "Fact projection and pure decisions for serial, multi-step Agent turns."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.context :as context]
            [ca.jhuo.harness.protocol :as protocol]
            [clojure.string :as str]))

(def initial-state
  {:phase :idle :messages [] :event/seq 0 :queue [] :pending nil :inbox []
   :limits contracts/limits :model-requests 0 :candidate-count 0})

(defn- invalid! [state event reason]
  (throw (ex-info "Invalid Agent event"
                  {:error/type :agent/invalid-event :phase (:phase state)
                   :event/type (:event/type event) :reason reason})))

(defn choose-model [root requested]
  (let [models (:harness/models root)
        selected (or requested (first (sort-by pr-str (keys models))))]
    (when-not (contains? models selected)
      (throw (ex-info "Selected model is unavailable"
                      {:error/type :agent/model-missing :model selected})))
    selected))

(defn- correlated! [state event kind]
  (let [c (:pending state)]
    (when-not (and (map? c) (string? (:request/id c))
                   (= (if (= kind :model/request) :awaiting-model :awaiting-tool) (:phase state))
                   (= kind (:command/type c))
                   (= (:command/id c) (:command/id event))
                   (= (:request/id c) (:request/id event))
                   (= (:attempt c) (:attempt event)))
      (invalid! state event :stale-or-unexpected-result))))

(defn- tool-fact [state event]
  (let [call (first (:queue state))]
    (when-not (and (= (:tool call) (:tool event)) (= (:call/id call) (:call/id event)))
      (invalid! state event :tool-call-mismatch))
    (let [queue (vec (rest (:queue state)))
          operator? (= :operator (:mode state))
          budget? (and (= "plugin_manager" (:tool event))
                       (= :package/budget (get-in event [:result :error :code])))
          activation (or (:activation event) (:activation state))
          stopping? (or activation (:stop-reason state) operator? budget?)]
      (cond-> state
          true (assoc :pending nil :queue queue :activation activation
                 :phase (cond (and stopping? (seq queue)) :skipping-tools
                              stopping? :finishing
                              (seq queue) :ready-tool
                              :else :ready-model))
          operator? (assoc :operator-result (:result event) :reply (pr-str (:result event)))
          budget? (assoc :stop-reason :candidate-budget :reply "Candidate package budget exhausted.")
          (and operator? (not budget?) (get-in event [:result :error]))
          (assoc :failure (get-in event [:result :error]) :stop-reason :operator-failed)
          (not operator?) (update :messages conj {:role :tool :tool (:tool event) :call/id (:call/id event)
                                                  :content (:result event)})))))

(defn apply-event
  "Project an already recorded fact. Never inspect a runtime or call a plugin."
  [state event]
  (when (and (:event/format event) (not= 1 (:event/format event)))
    (invalid! state event :unsupported-format))
  (when (and (:event/seq event) (not= (inc (:event/seq state)) (:event/seq event)))
    (invalid! state event :event-sequence))
  (let [next-state
        (case (:event/type event)
          :turn/start
          (do
            (when-not (= :idle (:phase state)) (invalid! state event :turn-already-active))
            (merge state
                   {:phase :ready-user :session/id (:session/id event) :task/id (:task/id event)
                    :turn/id (:turn/id event) :bundle-id (:bundle-id event) :revision (:revision event)
                    :mode (or (:mode event) :agent)
                    :model (:model event) :deadline-ms (:deadline-ms event)
                    :required-capabilities (or (:required-capabilities event) [])
                    :limits (merge contracts/limits (:limits event))
                    :queue [] :pending nil :retry-command nil :activation nil
                    :stop-reason nil :reply nil :failure nil :cancel-requested? false}
                   (when (not= (:task/id state) (:task/id event))
                     {:model-requests 0 :candidate-count 0 :operator-result nil
                      :context/work nil :context/summary-retry nil :context/force-compaction false :context/fragment-limit nil
                      :context/recovery-attempted? false
                      :context/task-start (count (:messages state))})))

          :user/message
          (do
            (when-not (and (#{:idle :ready-user} (:phase state)) (string? (:content event)))
              (invalid! state event :unexpected-user-input))
            (-> state (assoc :phase :ready-model)
                (update :messages conj {:role :user :content (:content event)})))

          :input/queued
          (do
            (when-not (and (string? (:input/id event)) (string? (:content event))
                           (#{:steer :follow-up} (:mode event))
                           (not-any? #(= (:input/id event) (:input/id %)) (:inbox state)))
              (invalid! state event :invalid-queued-input))
            (update state :inbox (fnil conj []) (select-keys event [:input/id :content :mode :options])))

          :input/claimed
          (let [input (first (filter #(= (:input/id event) (:input/id %)) (:inbox state)))
                steering? (= :steer (:delivery event))]
            (when-not (and input
                           (if steering?
                             (and (= :steer (:mode input))
                                  (#{:ready-model :finishing} (:phase state))
                                  (nil? (:pending state)) (empty? (:queue state))
                                  (not (:activation state)) (not (:stop-reason state)))
                             (= :ready-user (:phase state))))
              (invalid! state event :invalid-input-claim))
            (-> state
                (assoc :phase :ready-model :reply nil)
                (update :inbox #(filterv (fn [item] (not= (:input/id event) (:input/id item))) %))
                (update :messages conj {:role :user :content (:content input)})))

          :session/paused
          (do
            (when-not (boolean? (:paused? event)) (invalid! state event :invalid-pause))
            (cond-> (assoc state :paused? (:paused? event))
              (not (:paused? event)) (assoc :cancel-requested? false)))

          :task/stop-requested
          (do
            (when-not (and (not= :idle (:phase state)) (= (:task/id state) (:task/id event)))
              (invalid! state event :invalid-stop-request))
            (assoc state :cancel-requested? true))

          (:session/forked :session/imported)
          (do
            (when-not (and (= :idle (:phase state)) (zero? (:event/seq state))
                           (vector? (:messages event)) (string? (:source/session event))
                           (pos-int? (:source/seq event)) (string? (:source/digest event))
                           (or (= :session/forked (:event/type event))
                               (and (string? (:source/archive event))
                                    (vector? (:source/host-build-ids event)))))
              (invalid! state event :invalid-fork))
            (cond-> (assoc state :session/id (:session/id event) :messages (:messages event)
                           (if (= :session/forked (:event/type event)) :fork :import)
                           (select-keys event [:source/session :source/seq :source/digest :source/archive :source/host-build-ids]))
              (:context/summary event) (assoc :context/summary (:context/summary event))))

          :continuation/input
          (do
            (when-not (= :ready-user (:phase state)) (invalid! state event :unexpected-continuation))
            (if (= :operator (:mode state))
              (assoc state :phase :finishing :reply (pr-str (:operator-result state)))
              (-> state (assoc :phase :ready-model)
                  (update :messages conj {:role :user :content (:content event)}))))

          :operator/invoke
          (do
            (when-not (and (= :ready-user (:phase state)) (= :operator (:mode state))
                           (string? (get-in event [:call :tool])) (string? (get-in event [:call :call/id]))
                           (contains? (:call event) :arguments))
              (invalid! state event :unexpected-operator-input))
            (assoc state :phase :ready-tool :queue [(:call event)]))

          (:model/requested :tool/requested)
          (let [c (:command event) model? (= :model/requested (:event/type event))
                expected (if model? :ready-model :ready-tool)]
            (when-not (and (= expected (:phase state))
                           (= (if model? :model/request :tool/invoke) (:command/type c))
                           (string? (:command/id c)) (string? (:request/id c))
                           (pos-int? (:attempt c)))
              (invalid! state event :unexpected-request))
            (cond-> (assoc state :pending c :retry-command nil
                           :phase (if model? :awaiting-model :awaiting-tool))
              model? (assoc :model (:model c))
              model? (update :model-requests inc)))

          :model/result
          (do
            (correlated! state event :model/request)
            (let [response (protocol/normalize-response (:response event)
                                                        (get-in state [:limits :max-tool-calls-per-step]))]
              (cond
                (= :context/summary (get-in state [:pending :purpose]))
                (merge state {:pending nil :phase :ready-model}
                       (context/accept-progress (:pending state) response))
                (= :final (:type response))
                (-> state (assoc :pending nil :phase :finishing :reply (:content response) :context/recovery-attempted? false)
                    (update :messages conj {:role :assistant :content (:content response)}))
                :else
                (let [old-ids (set (mapcat #(map :call/id (:tool-calls %)) (:messages state)))]
                  (when (some old-ids (map :call/id (:calls response)))
                    (invalid! state event :reused-tool-call-id))
                  (-> state (assoc :pending nil :phase :ready-tool :queue (:calls response) :context/recovery-attempted? false)
                      (update :messages conj
                              (cond-> {:role :assistant :content (or (:content response) "")
                                       :tool-calls (:calls response)}
                                (:reasoning-content response)
                                (assoc :reasoning-content (:reasoning-content response))
                                (:reasoning response) (assoc :reasoning (:reasoning response)))))))))

          :model/failed
          (do (correlated! state event :model/request)
              (let [code (get-in event [:error :code])
                    interruption (case code :task/cancelled :cancelled :task/deadline :deadline nil)
                    recovery (case code
                               :model/context-overflow (context/recover-overflow state)
                               :context/summary-invalid (context/recover-summary state event)
                               nil)]
                (if recovery
                  (merge state {:pending nil :phase :ready-model} recovery)
                  (assoc state :pending nil :phase :finishing
                         :failure (when-not interruption (:error event))
                         :stop-reason (or interruption :model-failed)
                         :reply (if interruption "Task interrupted." "Model request failed.")))))

          (:tool/result :tool/failed)
          (do (correlated! state event :tool/invoke) (tool-fact state event))

          (:effect/decision :effect/requested :effect/result :effect/failed :effect/interrupted)
          (let [parent (or (:pending state) (:retry-command state))]
            (when-not (and (#{:awaiting-tool :ready-tool} (:phase state))
                           (= :tool/invoke (:command/type parent))
                           (= (:command/id parent) (:parent-command/id event)))
              (invalid! state event :unexpected-effect))
            ;; Nested results are facts for the workflow, not model messages.
            ;; In particular, an internal read cannot mark AGENTS.md as seen.
            state)

          :tool/skipped
          (do
            (when-not (= :skipping-tools (:phase state)) (invalid! state event :unexpected-skip))
            (tool-fact state event))

          :task/cancel
          (do
            (when (:pending state) (invalid! state event :unsettled-command))
            (assoc state :stop-reason (or (:reason event) :cancelled)
                   :phase (if (seq (:queue state)) :skipping-tools :finishing)
                   :reply "Task interrupted."))

          :command/interrupted
          (do
            (correlated! state event (get-in state [:pending :command/type]))
            (let [c (:pending state) attempt (inc (:attempt c))]
              (assoc state :pending nil
                     :phase (if (= :model/request (:command/type c)) :ready-model :ready-tool)
                     :retry-command (assoc c :attempt attempt
                                           :request/id (str (:command/id c) "/" attempt)))))

          :package/saved (update state :candidate-count inc)
          :runtime/activated (assoc state :last-installation (:installation event))
          :continuation/scheduled (assoc state :continuation/id (:continuation/id event))
          :continuation/claimed (assoc state :continuation/id (:continuation/id event))
          :continuation/completed (dissoc state :continuation/id)

          :turn/end
          (do
            (when (or (:pending state) (seq (:queue state)))
              (invalid! state event :unsettled-turn))
            (assoc state :phase :idle :model nil :last-reply (:reply event)
                   :last-status (:status event) :last-reason (:reason event)))

          (invalid! state event :unknown-event))]
    (assoc next-state :event/seq (inc (:event/seq state)))))

(defn- identify-command [state command]
  (let [id (str (or (:session/id state) "ephemeral") "/"
                (or (:turn/id state) "turn") "/" (:event/seq state) "/"
                (name (:command/type command)))]
    (assoc command :command/id id :request/id (str id "/1") :attempt 1
           :bundle-id (:bundle-id state) :task/id (:task/id state) :turn/id (:turn/id state))))

(defn- model-command [{:keys [root handler-registry]} state]
  (let [command {:command/type :model/request
                 :model (choose-model root (:model state))
                 :system (str/join "\n\n" (map #(if (string? %) % (:content %))
                                                (:harness/prompt-sections root)))
                 :messages (:messages state) :tools (:harness/tools root)
                 :context/summary (:context/summary state)
                 :context/work (:context/work state)
                 :context/summary-retry (:context/summary-retry state)
                 :context/force-compaction (:context/force-compaction state)
                 :context/fragment-limit (:context/fragment-limit state)
                 :context/task-start (get state :context/task-start 0)}
        rewritten (reduce (fn [c hook]
                            (let [f (get handler-registry (:handler hook))
                                  value (f c)]
                              (when-not (and (map? value) (= :model/request (:command/type value))
                                             (= (:model command) (:model value)))
                                (throw (ex-info "Hook returned an invalid request"
                                                {:error/type :agent/hook-invalid-result})))
                              value)) command (:harness/hooks root))]
    rewritten))

(defn decide
  "Choose one next command from immutable facts and the captured runtime view."
  [runtime-view state]
  (let [complete (fn [reason status]
                   {:command/type :turn/complete :content (or (:reply state) "")
                    :reason reason :status status :activation (:activation state)})
        command
        (case (:phase state)
          :ready-model
          (if (when-let [limit (get-in state [:limits :max-model-requests])]
                (>= (:model-requests state) limit))
            (complete :model-budget :incomplete)
            (or (:retry-command state) (model-command runtime-view state)))
          :ready-tool (or (:retry-command state)
                          (assoc (first (:queue state)) :command/type :tool/invoke))
          :skipping-tools (assoc (first (:queue state)) :command/type :tool/skip
                                 :reason (if (:activation state) :runtime-updated (:stop-reason state)))
          :finishing (complete (or (:stop-reason state)
                                    (when (:activation state) :runtime-updated) :complete)
                                (cond (:failure state) :failed (:stop-reason state) :incomplete
                                      (:activation state) :updated :else :completed))
          nil)]
    (when command (if (:command/id command) command (identify-command state command)))))

(defn advance [runtime-view state event]
  (let [next-state (if event (apply-event state event) state)
        command (decide runtime-view next-state)]
    {:state next-state :commands (if command [command] [])}))

(defn replay
  "Replay facts only. Older arities retain an ignored runtime-view argument."
  ([events] (reduce apply-event initial-state events))
  ([_ events] (replay events))
  ([_ state events] (reduce apply-event state events)))

(defn advance-handler [{:keys [input]}]
  (advance (:runtime-view input) (get-in input [:input :state]) (get-in input [:input :event])))
