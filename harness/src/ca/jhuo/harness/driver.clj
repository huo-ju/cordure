(ns ca.jhuo.harness.driver
  "Serial external execution over a single captured HarnessBundle."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.events :as events]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.middleware :as middleware]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [clojure.data.json :as json])
  (:import [java.util UUID]
           [java.util.concurrent Callable FutureTask TimeUnit TimeoutException ExecutionException]))

(defn- fail! [code] (throw (ex-info "External command failed" {:error/type code})))

(defn check-context! [{:keys [cancelled? deadline-ms clock]
                      :or {cancelled? (constantly false) clock #(System/currentTimeMillis)}}]
  (when (cancelled?) (fail! :task/cancelled))
  (when (and deadline-ms (>= (clock) deadline-ms)) (fail! :task/deadline)))

(defn- bounded-call [f context timeout-ms managed?]
  (check-context! context)
  ;; Management publication must not be interrupted between the SQL commit and
  ;; its receipt. Managed adapters enforce their own I/O bounds and cancellation.
  (if managed?
    (let [check-open! #(check-context! context)]
      (f check-open! (fn [invoke!] (check-open!) (invoke!))))
    (let [gate (Object.)
          open? (volatile! true)
          effect-thread (volatile! nil)
          end (when timeout-ms (+ (System/nanoTime) (* 1000000 timeout-ms)))
          check-open! (fn []
                        (when-not @open? (fail! :middleware/next-closed))
                        (check-context! context)
                        (when (and end (>= (System/nanoTime) end)) (fail! :adapter/timeout)))
          run-effect! (fn [invoke!]
                        (locking gate
                          (check-open!)
                          (vreset! effect-thread (Thread/currentThread)))
                        (try (invoke!)
                             (finally (locking gate (vreset! effect-thread nil)))))
          task (FutureTask. ^Callable #(f check-open! run-effect!))
          thread (doto (Thread. task) (.setDaemon true) (.start))]
      (try
        (loop []
          (check-open!)
          (let [value (try [:value (.get task 10 TimeUnit/MILLISECONDS)]
                           (catch TimeoutException _ [:waiting]))]
            (if (= :value (first value)) (second value) (recur))))
        (catch ExecutionException e (throw (.getCause e)))
        (finally
          (locking gate
            (vreset! open? false)
            (when-some [^Thread delegate @effect-thread]
              (when-not (identical? delegate thread) (.interrupt delegate))))
          (when-not (.isDone task) (.cancel task true))
          (when (.isAlive thread) (.interrupt thread)))))))

(defn prepare-command
  ([bundle command] (prepare-command bundle command {}))
  ([bundle command context]
   (try
     (if (or (:preparation/error command) (> (get command :attempt 1) 1))
       command
       (let [prepared (middleware/prepare bundle command)]
         (if (= :model/request (:command/type prepared))
           (let [descriptor (get-in bundle [:runtime :root :harness/models (:model prepared)])]
             (if-let [prepare-key (:prepare-request descriptor)]
               (let [prepare (get (:handler-registry (runtime/runtime-view bundle)) prepare-key)]
                 (when-not prepare (fail! :model/prepare-missing))
                 (let [request (prepare {:command prepared :model descriptor})]
                   (when (> (alength (files/utf8 (json/write-str (schema/json-value request))))
                            (:model-input-bytes contracts/limits))
                     (fail! :model/input-limit))
                   (assoc prepared :provider/request request)))
               (do
                 (when (> (alength (files/utf8 (json/write-str (schema/json-value prepared))))
                          (:model-input-bytes contracts/limits))
                   (fail! :model/input-limit))
                 prepared)))
           (let [descriptor (get-in bundle [:runtime :root :harness/tools (:tool prepared)])
                 prepared (cond-> prepared (:recovery descriptor) (assoc :recovery (:recovery descriptor)))]
             (when (:input-schema descriptor)
               (schema/validate! (:input-schema descriptor) (:arguments prepared)))
             (if-let [prepare-key (:prepare-adapter descriptor)]
               (let [prepare (get-in bundle [:adapter-registry prepare-key])
                     input (prepare {:command prepared :tool descriptor :context context})]
                 (assoc prepared :tool/input input :input/digest (files/digest input)))
               prepared)))))
     (catch Exception e (assoc command :preparation/error (:error (protocol/error-value e)))))))

(defn- effect-recovery? [command]
  (and (= :tool/invoke (:command/type command)) (> (get command :attempt 1) 1)
       (#{:reconcile :unknown} (:recovery command))))

(defn execute-command!
  ([bundle command] (execute-command! bundle command {}))
  ([bundle command context]
   (let [{:keys [adapter-registry]} bundle
         root (get-in bundle [:runtime :root])
         limits (merge contracts/limits (:limits context))
         model? (= :model/request (:command/type command))
         descriptor (get-in root [(if model? :harness/models :harness/tools)
                                 (if model? (:model command) (:tool command))])
         recovering? (effect-recovery? command)
         adapter (get adapter-registry ((if recovering? :recover-adapter :adapter) descriptor))]
     (try
       (when-let [error (:preparation/error command)]
         (throw (ex-info "Command preparation failed" (merge (:details error) {:error/type (:code error)}))))
       (when-not descriptor (fail! (if model? :model/unavailable :tool/unavailable)))
       (when-not adapter (fail! :driver/adapter-missing))
       (when (and (not model?) (not= (:recovery command) (:recovery descriptor)))
         (fail! :driver/recovery-mismatch))
       (when (and (not model?) (:input-schema descriptor))
         (schema/validate! (:input-schema descriptor) (:arguments command)))
       (let [invoke #(adapter (merge {:command command :context context}
                                     (if model? {:model descriptor} {:tool descriptor})))
             ;; Reconciliation must consult the original effect's receipt even if
             ;; middleware would short-circuit an ordinary invocation.
             chain (when-not recovering? (seq (middleware/layers bundle command)))
             result (bounded-call (fn [check-open! run-effect!]
                                    (if chain
                                      (middleware/execute! adapter-registry chain command check-open! run-effect! invoke)
                                      (invoke)))
                                  ;; Recover committed effects even after the task deadline.
                                  ;; The adapter still sees the original context and must
                                  ;; check it before performing any new effect.
                                  (if recovering? (dissoc context :cancelled? :deadline-ms) context)
                                  (if model? (:model-timeout-ms limits)
                                              (:worker-timeout-ms limits))
                                  (:managed? descriptor))
             value (if (instance? ca.jhuo.harness.protocol.ActivationResult result) (:value result) result)]
         (when (> (alength (files/utf8 (json/write-str (schema/json-value value))))
                  (if model? (:model-output-bytes limits) (:worker-output-bytes limits)))
           (fail! :adapter/output-limit))
         (when (and (not model?) (:output-schema descriptor))
           (schema/validate! (:output-schema descriptor) value))
         (protocol/result-event command
                                (if model? (protocol/normalize-response result (:max-tool-calls-per-step limits)) result)))
       (catch Exception e (protocol/failed-event command e))))))

(defn- transition [bundle state event]
  (runtime/run-entry bundle runtime/agent-entry {:state state :event event}))

(defn- record-transition [bundle state event {:keys [record! events-since!]
                                             :or {record! identity} :as options}]
  (let [recorded (record! event)
        facts (if events-since! (events-since! (:event/seq state)) [recorded])]
    (when-not (seq facts) (fail! :driver/missing-recorded-fact))
    (let [next (reduce (fn [t fact] (transition bundle (:state t) fact)) {:state state} facts)]
      (doseq [fact facts]
        (events/notify! (:on-event options)
                        (assoc fact :durable? true :session/id (get-in next [:state :session/id])
                               :purpose (or (get-in fact [:command :purpose]) (get-in state [:pending :purpose])))))
      (assoc next :events (vec facts)))))

(defn- synchronize [bundle current options]
  (let [state (:state current)
        facts (when-let [since! (:events-since! options)] (since! (:event/seq state)))
        next (reduce (fn [t fact] (transition bundle (:state t) fact))
                     current facts)]
    (doseq [fact facts]
      (events/notify! (:on-event options)
                      (assoc fact :durable? true :session/id (get-in next [:state :session/id]))))
    (assoc next :events (vec facts))))

(defn- steering-input [state command]
  (when (and (#{:ready-model :finishing} (:phase state))
             (not (:retry-command state)) (not (:activation state))
             (not (:stop-reason state)) (not (:paused? state))
             (not= :context/summary (:purpose command)))
    (first (filter #(= :steer (:mode %)) (:inbox state)))))

(defn continue-turn!
  "Continue a restored or just-started turn. record! commits facts before I/O;
  events-since! also drains facts atomically committed by management tools."
  [bundle state options]
  (let [clock (or (:clock options) #(System/currentTimeMillis))
        cancelled? (or (:cancelled? options) (constantly false))]
    (loop [t (transition bundle state nil) events [] commands []]
      (let [t (synchronize bundle t options)
            events (into events (:events t))
            state (:state t) command (first (:commands t))
            steering (steering-input state command)]
        (when-not command (fail! :driver/no-command))
        (cond
          steering
          (let [next (record-transition bundle state
                                       {:event/id (str "claim/" (files/digest [(:session/id state) (:input/id steering)]))
                                        :event/type :input/claimed :input/id (:input/id steering) :delivery :steer} options)]
            (recur next (into events (:events next)) commands))

          (and (not (:stop-reason state))
                 (not (effect-recovery? command))
                 (not (#{:turn/complete :tool/skip} (:command/type command)))
                 (or (cancelled?) (:cancel-requested? state)
                     (and (:deadline-ms state) (>= (clock) (:deadline-ms state)))))
          (let [next (record-transition bundle state
                                       {:event/id (str (:turn/id state) "/cancel")
                                        :event/type :task/cancel
                                        :reason (if (or (cancelled?) (:cancel-requested? state)) :cancelled :deadline)} options)]
            (recur next (into events (:events next)) commands))
          :else
          (case (:command/type command)
            :turn/complete
            (let [next (record-transition bundle state
                                         {:event/id (str (:turn/id state) "/end") :event/type :turn/end
                                          :reply (:content command) :reason (:reason command)
                                          :status (:status command)} options)]
              {:state (:state next) :events (into events (:events next))
               :commands (conj commands command) :reply (:content command)
               :status (:status command) :reason (:reason command) :activation (:activation command)})

            :tool/skip
            (let [next (record-transition bundle state
                                         {:event/id (str (:command/id command) "/skipped") :event/type :tool/skipped
                                          :tool (:tool command) :call/id (:call/id command)
                                          :result {:error {:code :tool/skipped :reason (:reason command)}}} options)]
              (recur next (into events (:events next)) (conj commands command)))

            (:model/request :tool/invoke)
            (let [command (if (:retry-command state) command
                              (prepare-command bundle command (merge (:context options) {:state state :bundle bundle
                                                                                        :clock clock :cancelled? cancelled?
                                                                                        :deadline-ms (:deadline-ms state)})))
                  requested (record-transition bundle state (protocol/requested-event command) options)
                  context (merge (:context options)
                                 {:state (:state requested) :bundle bundle :clock clock :cancelled? cancelled?
                                  :deadline-ms (:deadline-ms state) :limits (:limits state)
                                  :request/id (:request/id command)
                                  :on-event (fn [event]
                                              (events/notify! (:on-event options)
                                                              (assoc event :session/id (:session/id state))))})
                  _ (when-let [before (:before-execute options)] (before command))
                  result (execute-command! bundle command context)
                  _ (when-let [after (:after-execute options)] (after command result))
                  ;; Invalid or reused model call IDs become recorded failures,
                  ;; never a non-replayable successful model/result fact.
                  result (try (agent/apply-event (:state requested) result) result
                              (catch Exception e
                                (let [metadata (get-in result [:response :provider/metadata])
                                      failure (protocol/failed-event command
                                                                      (ex-info (.getMessage e)
                                                                               (cond-> (ex-data e) metadata (assoc :provider/metadata metadata)) e))]
                                  (cond-> failure
                                    (= :model/result (:event/type result))
                                    (assoc :rejected-response (:response result))))))
                  next (record-transition bundle (:state requested) result options)]
              (recur next (into (into events (:events requested)) (:events next))
                     (conj commands command)))

            (fail! :driver/unsupported-command)))))))

(defn run-turn!
  ([bundle state user-event] (run-turn! bundle state user-event {}))
  ([bundle state user-event options]
   (let [clock (or (:clock options) #(System/currentTimeMillis))
         limits (merge contracts/limits (:limits options))
         session-id (or (:session-id options) (str (UUID/randomUUID)))
         task-id (or (:task-id options) (str (UUID/randomUUID)))
         turn-id (or (:turn-id options) (str (UUID/randomUUID)))
         start {:event/id (str turn-id "/start") :event/type :turn/start
                :session/id session-id :task/id task-id :turn/id turn-id
                :mode (or (:mode options) :agent)
                :bundle-id (:bundle-id bundle) :revision (:revision bundle)
                :model (agent/choose-model (get-in bundle [:runtime :root]) (:model user-event))
                :required-capabilities (contracts/requirements! (:required-capabilities options))
                :limits limits :deadline-ms (when-let [timeout (:task-timeout-ms limits)] (+ (clock) timeout))}
         ;; Begin may be one SQLite transaction. Notify only after it commits.
         begin-options (dissoc options :on-event)
         begin (fn []
                 (let [started (record-transition bundle state start begin-options)
                       entered (record-transition bundle (:state started)
                                                  (assoc user-event :event/id (str turn-id "/input")) begin-options)]
                   [started entered]))
         [started entered] (if-let [within (:with-transaction! options)] (within begin) (begin))
         _ (doseq [fact (concat (:events started) (:events entered))]
             (events/notify! (:on-event options) (assoc fact :durable? true :session/id session-id)))
         result (continue-turn! bundle (:state entered) options)]
     (update result :events #(into (into (:events started) (:events entered)) %)))))

(defn run-current-turn! [active-bundle state user-event]
  (run-turn! @active-bundle state user-event))
