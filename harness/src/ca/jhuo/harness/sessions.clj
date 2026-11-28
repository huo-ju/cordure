(ns ca.jhuo.harness.sessions
  "Persistent input and branch controls; these operations never wait for model I/O."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str])
  (:import [java.util UUID]))

(defn- fail! [code] (throw (ex-info "Session control failed" {:error/type code})))
(defn valid-id! [id]
  (when-not (and (string? id) (not (str/blank? id)) (<= (count id) 512))
    (fail! :session/invalid-id))
  id)
(defn state [s id] (agent/replay (store/events s id)))
(defn- existing [s event-id]
  (some-> (first (store/query s "SELECT data FROM events WHERE event_id=?" [event-id]))
          :data files/decode))

(defn record! [s id event]
  (store/transaction!
   s (fn [s]
       (when-not (existing s (:event/id event))
         (agent/apply-event (state s id) event))
       (store/append-event! s id event))))

(defn enqueue!
  [s id content {:keys [input-id mode limits required-capabilities]
                 :or {mode :steer} :as options}]
  (valid-id! id)
  (when-not (and (string? content) (not (str/blank? content))
                 (<= (alength (files/utf8 content)) 262144)
                 (#{:steer :follow-up} mode)
                 (every? #{:input-id :mode :limits :required-capabilities} (keys options))
                 (or (nil? limits) (map? limits)))
    (fail! :session/invalid-input))
  (when required-capabilities (contracts/requirements! required-capabilities))
  (let [input-id (valid-id! (or input-id (str (UUID/randomUUID))))
        event {:event/id (str "input/" (files/digest [id input-id]))
               :event/type :input/queued :input/id input-id :content content :mode mode
               :options (select-keys options [:limits :required-capabilities])}]
    (store/transaction!
     s (fn [s]
         (when (and (not (existing s (:event/id event))) (>= (count (:inbox (state s id))) 128))
           (fail! :session/inbox-limit))
         (record! s id event)))
    {:session/id id :input/id input-id :status :queued}))

(defn pause! [s id paused?]
  (store/transaction!
   s (fn [s]
       (let [current (state s (valid-id! id))]
         (when (not= (boolean (:paused? current)) paused?)
           (record! s id {:event/id (str "pause/" (UUID/randomUUID))
                          :event/type :session/paused :paused? paused?}))))))

(defn cancel! [s id]
  (store/transaction!
   s (fn [s]
       (let [current (state s (valid-id! id))]
         (pause! s id true)
         (when (and (not= :idle (:phase current)) (not (:cancel-requested? current)))
           (record! s id {:event/id (str (:task/id current) "/stop-requested")
                          :event/type :task/stop-requested :task/id (:task/id current)}))
         {:session/id id :paused? true :active? (not= :idle (:phase current))}))))

(defn closed-snapshot
  "Return conversation data at a closed turn boundary, or nil for an invalid boundary."
  [events through]
  (let [boundary? #(and (= :turn/end (:event/type %))
                        (#{:completed :failed :incomplete} (:status %)))
        boundary (if through
                   (first (filter #(= through (:event/seq %)) events))
                   (last (filter boundary? events)))]
    (when (boundary? boundary)
      (let [prefix (filterv #(<= (:event/seq %) (:event/seq boundary)) events)
            parent (agent/replay prefix)]
        {:source/seq (:event/seq boundary) :source/digest (files/digest prefix)
         :messages (:messages parent) :context/summary (:context/summary parent)}))))

(defn fork!
  [s source-id target-id through]
  (valid-id! source-id)
  (valid-id! target-id)
  (when (= source-id target-id) (fail! :session/fork-self))
  (store/transaction!
   s (fn [s]
       (let [snapshot (or (closed-snapshot (store/events s source-id) through) (fail! :session/fork-boundary))
             event (assoc snapshot :event/id (str "fork/" (files/digest target-id))
                                   :event/type :session/forked :session/id target-id
                                   :source/session source-id)]
         (when (and (seq (store/events s target-id)) (not (existing s (:event/id event))))
           (fail! :session/exists))
         (record! s target-id event)
         (select-keys event [:session/id :source/session :source/seq :source/digest])))))
