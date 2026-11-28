(ns ca.jhuo.harness.app
  "The host session facade: durable inputs and serial turn execution."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.bootstrap :as bootstrap]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.events :as events]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.sessions :as sessions]
            [ca.jhuo.harness.store :as store])
  (:import [java.util UUID]
           [java.util.function Function]))

(declare close! run-task! resume!)

(defn host-build-id [model-build-id]
  (bootstrap/host-build-id model-build-id))

(defn open!
  "Open a host, reusing persisted configuration when none is supplied.
  Credentials are resolved by reference only when requests are dispatched."
  [options]
  (bootstrap/open! options {:run! run-task! :resume! resume! :close! close!}))

(defn close! [manager]
  (try (platform/close! (:platform manager))
       (finally (.close ^java.io.Closeable (:store manager)))))

(defn session-state [manager session-id]
  (agent/replay (store/events (:store manager) session-id)))

(defn- session-lock [manager session-id]
  (sessions/valid-id! session-id)
  (.computeIfAbsent ^java.util.concurrent.ConcurrentHashMap (:session-locks manager) session-id
                     (reify Function (apply [_ _] (Object.)))))

(defn- cancellation [manager session-id]
  (.computeIfAbsent ^java.util.concurrent.ConcurrentHashMap (:cancellations manager) session-id
                     (reify Function (apply [_ _] (atom false)))))

(defn enqueue!
  "Persist an input without waiting for the session's execution lock."
  ([manager session-id content] (enqueue! manager session-id content {}))
  ([manager session-id content options]
   (sessions/enqueue! (:store manager) session-id content options)))

(defn pending-inputs [manager session-id]
  (:inbox (session-state manager (sessions/valid-id! session-id))))

(defn cancel!
  "Pause queued work and cancel the active request cooperatively."
  [manager session-id]
  (store/transaction!
   (:store manager)
   (fn [s]
     (let [result (sessions/cancel! s session-id)]
       (reset! (cancellation manager session-id) true)
       result))))

(defn- unpause! [manager session-id]
  (store/transaction!
   (:store manager)
   (fn [s]
     (sessions/pause! s session-id false)
     (reset! (cancellation manager session-id) false))))

(defn fork!
  "Branch history at a closed turn. Workspace and installation remain shared."
  ([manager source-id target-id] (fork! manager source-id target-id nil))
  ([manager source-id target-id through]
   (sessions/fork! (:store manager) source-id target-id through)))

(defn- options [manager session-id extra]
  (merge extra
         {:session-id session-id
          :cancelled? (let [signal (cancellation manager session-id)
                            external (or (:cancelled? extra) (constantly false))]
                        #(or @signal (external)))
          :record! #(store/record-event! (:store manager) session-id %)
          :events-since! #(store/events-since (:store manager) session-id %)
          :with-transaction! (fn [f] (store/transaction! (:store manager) (fn [_] (f))))}))

(defn- finish-task! [manager session-id result extra]
  (loop [result result turns [result]]
    (manager/complete-continuation! manager session-id (:state result))
    (let [state (session-state manager session-id)
          bundle (manager/claim-continuation! manager session-id state)
          current (session-state manager session-id)]
      (doseq [fact (store/events-since (:store manager) session-id (get-in result [:state :event/seq]))]
        (events/notify! (:on-event extra) (assoc fact :durable? true :session/id session-id)))
      (if bundle
        (let [next (driver/continue-turn! bundle current
                                          (options manager session-id extra))]
          (recur next (conj turns next)))
        (assoc result :state current
               :turns (mapv #(select-keys % [:status :reason :reply :activation]) turns))))))

(defn- execute-input! [manager session-id state input extra]
  (let [bundle (manager/capture! manager)
        result (driver/run-turn! bundle state input
                                 (options manager session-id (assoc extra :task-id (str (UUID/randomUUID)))))]
    (finish-task! manager session-id result extra)))

(defn- drain-queued! [manager session-id result extra start-idle?]
  (loop [result result turns (:turns result) claimed [] start-idle? start-idle?]
    (let [state (session-state manager session-id)
          input (when (and (= :idle (:phase state)) (not (:paused? state))
                           (or start-idle? (= :completed (:status result))))
                  (first (:inbox state)))]
      (if input
        (let [next (execute-input! manager session-id state
                                   {:event/type :input/claimed :input/id (:input/id input) :delivery :task}
                                   (merge extra (:options input) {:mode :agent}))]
          (recur next (into (vec turns) (:turns next)) (conj claimed (:input/id input)) false))
        (cond-> (assoc result :state state :turns turns)
          (seq claimed) (assoc :completed-inputs claimed))))))

(defn- run-input! [manager session-id input extra]
  (let [lock (session-lock manager session-id)]
   (locking lock
    (let [state (session-state manager session-id)]
      (when (or (not= :idle (:phase state))
                (some #(not= :completed (:status %)) (store/continuations (:store manager) session-id)))
        (throw (ex-info "Resume the unfinished task before starting another" {:error/type :session/busy})))
      (unpause! manager session-id)
      (let [result (execute-input! manager session-id (session-state manager session-id) input extra)]
        (if (= :operator (:mode extra)) result
            (drain-queued! manager session-id result extra false)))))))

(defn run-task!
  ([manager session-id content] (run-task! manager session-id content {}))
  ([manager session-id content extra]
   (run-input! manager session-id {:event/type :user/message :content content} (assoc extra :mode :agent))))

(defn invoke-tool!
  "Execute an explicit operator tool through the same durable command protocol."
  ([manager session-id tool arguments] (invoke-tool! manager session-id tool arguments {}))
  ([manager session-id tool arguments extra]
   (when-not (and (string? tool) (<= 1 (count tool) 128) (map? arguments))
     (throw (ex-info "Invalid operator tool invocation" {:error/type :operator/arguments})))
   (let [result (run-input! manager session-id
                             {:event/type :operator/invoke
                              :call {:tool tool :call/id (str (UUID/randomUUID)) :arguments arguments}}
                             (assoc extra :mode :operator))]
     (assoc result :result (get-in result [:state :operator-result])))))

(defn operate!
  "Execute an operator package action without a model response. A publication
  still finishes and claims its unique continuation."
  ([manager session-id arguments] (operate! manager session-id arguments {}))
  ([manager session-id arguments extra]
   (invoke-tool! manager session-id "plugin_manager" arguments extra)))

(defn- resume-session! [manager session-id extra explicit?]
  (let [lock (session-lock manager session-id)]
   (locking lock
    (when explicit? (unpause! manager session-id))
    (let [before (session-state manager session-id)]
      (if (:paused? before)
        {:state before :status :paused :reply (:last-reply before)}
        (do
          (store/interrupt-commands! (:store manager) session-id)
          (let [state (session-state manager session-id)
                idle? (= :idle (:phase state))
                result (if idle?
                         {:state state :reply (:last-reply state) :status (:last-status state) :reason (:last-reason state)}
                         (driver/continue-turn! (manager/bundle-for manager (:revision state)) state
                                                (options manager session-id extra)))
                result (finish-task! manager session-id result extra)]
            (drain-queued! manager session-id result extra
                           (and idle? (= (:turn/id state) (get-in result [:state :turn/id]))
                                (or explicit? (nil? (:last-status state))))))))))))

(defn resume!
  "Explicitly resume interrupted or paused work, then drain queued tasks."
  ([manager session-id] (resume! manager session-id {}))
  ([manager session-id extra] (resume-session! manager session-id extra true)))

(defn pump!
  "Run eligible queued work. Unlike resume!, respect a durable pause."
  ([manager session-id] (pump! manager session-id {}))
  ([manager session-id extra] (resume-session! manager session-id extra false)))
