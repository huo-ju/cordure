(ns ca.jhuo.harness.agent
  "Pure one-tool-call Agent state machine for a captured Harness runtime view."
  (:require [clojure.string :as str]))

(def initial-state
  {:phase :idle
   :messages []
   :model nil
   :tool-used? false
   :pending-tool nil})

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- invalid-event! [phase event-type reason]
  (fail! "Invalid Harness Agent event"
         {:error/type :agent/invalid-event
          :phase phase
          :event/type event-type
          :reason reason}))

(defn- prompt-content [section]
  (if (string? section) section (:content section)))

(defn- system-prompt [root]
  (str/join "\n\n" (map prompt-content (:harness/prompt-sections root))))

(defn- choose-model [root requested]
  (let [models (:harness/models root)
        model (or requested (first (sort-by pr-str (keys models))))]
    (when-not (contains? models model)
      (fail! "Requested model is unavailable"
             {:error/type :agent/model-missing
              :model model}))
    model))

(defn- apply-hooks [runtime-view command]
  (reduce
   (fn [command {:keys [handler]}]
     (let [next-command ((get (:handler-registry runtime-view) handler)
                         command)]
       (when-not (and (map? next-command)
                      (= :model/request (:command/type next-command)))
         (fail! "Hook must return a model request command"
                {:error/type :agent/hook-invalid-result
                 :handler handler}))
       next-command))
   command
   (get-in runtime-view [:root :harness/hooks])))

(defn- model-command [runtime-view state]
  (let [root (:root runtime-view)]
    (apply-hooks
     runtime-view
     {:command/type :model/request
      :model (:model state)
      :system (system-prompt root)
      :messages (:messages state)
      :tools (:harness/tools root)})))

(defn- user-message [runtime-view state event]
  (when-not (= :idle (:phase state))
    (invalid-event! (:phase state) :user/message :turn-already-active))
  (when-not (string? (:content event))
    (invalid-event! (:phase state) :user/message :content-must-be-string))
  (let [model (choose-model (:root runtime-view) (:model event))
        next-state (-> state
                       (assoc :phase :awaiting-model
                              :model model
                              :tool-used? false
                              :pending-tool nil)
                       (update :messages conj
                               {:role :user :content (:content event)}))]
    {:state next-state
     :commands [(model-command runtime-view next-state)]}))

(defn- final-response [state response]
  (when-not (string? (:content response))
    (invalid-event! (:phase state) :model/result
                    :final-content-must-be-string))
  (let [next-state (-> state
                       (assoc :phase :idle
                              :model nil
                              :tool-used? false
                              :pending-tool nil)
                       (update :messages conj
                               {:role :assistant :content (:content response)}))]
    {:state next-state
     :commands [{:command/type :turn/complete
                 :content (:content response)}]}))

(defn- tool-call-response [runtime-view state response]
  (when (:tool-used? state)
    (fail! "A turn may invoke at most one tool"
           {:error/type :agent/tool-limit
            :limit 1}))
  (let [{tool :tool call-id :call/id arguments :arguments} response
        tools (get-in runtime-view [:root :harness/tools])]
    (when-not (contains? tools tool)
      (fail! "Model requested an unavailable tool"
             {:error/type :agent/tool-missing
              :tool tool}))
    (when-not (some? call-id)
      (invalid-event! (:phase state) :model/result :call-id-required))
    (let [pending {:tool tool :call/id call-id}
          next-state (-> state
                         (assoc :phase :awaiting-tool
                                :tool-used? true
                                :pending-tool pending)
                         (update :messages conj
                                 {:role :assistant
                                  :tool-call {:tool tool
                                              :call/id call-id
                                              :arguments arguments}}))]
      {:state next-state
       :commands [{:command/type :tool/invoke
                   :tool tool
                   :call/id call-id
                   :arguments arguments}]})))

(defn- model-result [runtime-view state event]
  (when-not (contains? #{:awaiting-model :awaiting-final} (:phase state))
    (invalid-event! (:phase state) :model/result :model-result-not-expected))
  (let [response (:response event)]
    (when-not (map? response)
      (invalid-event! (:phase state) :model/result :response-must-be-map))
    (case (:type response)
      :final (final-response state response)
      :tool-call (tool-call-response runtime-view state response)
      (invalid-event! (:phase state) :model/result :unknown-response-type))))

(defn- tool-result [runtime-view state event]
  (when-not (= :awaiting-tool (:phase state))
    (invalid-event! (:phase state) :tool/result :tool-result-not-expected))
  (let [pending (:pending-tool state)]
    (when-not (= (:call/id pending) (:call/id event))
      (invalid-event! (:phase state) :tool/result :call-id-mismatch))
    (when-not (= (:tool pending) (:tool event))
      (invalid-event! (:phase state) :tool/result :tool-mismatch))
    (let [next-state (-> state
                         (assoc :phase :awaiting-final :pending-tool nil)
                         (update :messages conj
                                 {:role :tool
                                  :tool (:tool event)
                                  :call/id (:call/id event)
                                  :content (:result event)}))]
      {:state next-state
       :commands [(model-command runtime-view next-state)]})))

(defn advance
  "Apply one event and return `{:state next-state :commands [...]}`.

  The runtime-view must come from the HarnessBundle captured for this turn."
  [runtime-view session-state event]
  (when-not (map? event)
    (invalid-event! (:phase session-state) nil :event-must-be-map))
  (case (:event/type event)
    :user/message (user-message runtime-view session-state event)
    :model/result (model-result runtime-view session-state event)
    :tool/result (tool-result runtime-view session-state event)
    (invalid-event! (:phase session-state) (:event/type event)
                    :unknown-event-type)))

(defn replay
  "Purely replay recorded input/result events. No adapter is resolved or run."
  ([runtime-view events]
   (replay runtime-view initial-state events))
  ([runtime-view state events]
   (reduce (fn [state event]
             (:state (advance runtime-view state event)))
           state
           events)))

(defn advance-handler
  "Cordure component handler exposing `advance` through `run-entry`."
  [{:keys [input]}]
  (advance (:runtime-view input)
           (get-in input [:input :state])
           (get-in input [:input :event])))
