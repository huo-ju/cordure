(ns ca.jhuo.harness.driver
  "Thin external-command driver for one already captured HarnessBundle."
  (:require [ca.jhuo.harness.runtime :as harness-runtime]))

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- adapter [bundle adapter-key command-type]
  (if-not (contains? (:adapter-registry bundle) adapter-key)
    (fail! "Command adapter is missing from captured HarnessBundle"
           {:error/type :driver/adapter-missing
            :command/type command-type
            :adapter adapter-key})
    (get (:adapter-registry bundle) adapter-key)))

(defn execute-command!
  "Execute one model/tool command using only the captured bundle.

  Adapter contracts:
  model adapter receives `{:command c :model descriptor}` and returns a model
  response; tool adapter receives `{:command c :tool descriptor}` and returns
  the tool result value."
  [bundle command]
  (let [root (get-in bundle [:runtime :root])]
    (case (:command/type command)
      :model/request
      (let [model-key (:model command)
            descriptor (get-in root [:harness/models model-key])
            adapter-fn (adapter bundle (:adapter descriptor) :model/request)]
        {:event/type :model/result
         :response (adapter-fn {:command command :model descriptor})})

      :tool/invoke
      (let [tool-key (:tool command)
            descriptor (get-in root [:harness/tools tool-key])
            adapter-fn (adapter bundle (:adapter descriptor) :tool/invoke)]
        {:event/type :tool/result
         :tool tool-key
         :call/id (:call/id command)
         :result (adapter-fn {:command command :tool descriptor})})

      (fail! "Driver cannot execute this command"
             {:error/type :driver/unsupported-command
              :command/type (:command/type command)}))))

(defn run-turn!
  "Run one complete turn with a bundle already captured by the caller."
  [bundle state user-event]
  (loop [transition (harness-runtime/run-entry
                     bundle harness-runtime/agent-entry
                     {:state state :event user-event})
         events [user-event]
         commands []]
    (let [emitted (:commands transition)]
      (when-not (= 1 (count emitted))
        (fail! "P1 Agent must emit exactly one command per transition"
               {:error/type :driver/invalid-command-count
                :count (count emitted)}))
      (let [command (first emitted)
            commands (conj commands command)]
        (if (= :turn/complete (:command/type command))
          {:state (:state transition)
           :events events
           :commands commands
           :reply (:content command)}
          (let [event (execute-command! bundle command)]
            (recur (harness-runtime/run-entry
                    bundle harness-runtime/agent-entry
                    {:state (:state transition) :event event})
                   (conj events event)
                   commands)))))))

(defn run-current-turn!
  "Deref an application's active atom exactly once, then pin that bundle."
  [active-bundle state user-event]
  (let [captured-bundle @active-bundle]
    (run-turn! captured-bundle state user-event)))
