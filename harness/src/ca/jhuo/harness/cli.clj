(ns ca.jhuo.harness.cli
  "Headless command line for the host; config is trusted local EDN."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.session-scheduler :as scheduler]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str]))

(defn observer
  "Capture the output writer; callbacks may arrive from the HTTP reader thread."
  [mode writer]
  (when-not (#{:none :text :edn} mode)
    (throw (ex-info "events must be :none, :text or :edn" {:error/type :cli/arguments})))
  (when-not (= :none mode)
    (fn [event]
      (locking writer
        (binding [*out* writer]
          (if (= :edn mode)
            (prn event)
            (case (:event/type event)
              :model/delta (when-not (= :context/summary (:purpose event))
                             (when-let [text (get-in event [:delta :content])] (print text)))
              :tool/requested (println (str "\n[tool " (get-in event [:command :tool]) "]"))
              :model/requested (when (= :context/summary (or (:purpose event) (get-in event [:command :purpose])))
                                 (println "\n[summarizing earlier context]"))
              :turn/end (println)
              nil))
          (flush))))))

(defn- records! [config section]
  ;; Store inspection remains available even if the recorded host build cannot
  ;; be rebuilt. It never loads candidates or initializes a model/worker.
  (with-open [s (store/open! (:directory config))]
    (case section
      "packages" (store/records s :packages)
      "evaluations" (store/records s :evaluations)
      "installations" (mapv (comp files/decode :data)
                            (store/query s "SELECT data FROM installations ORDER BY revision" []))
      "sessions" (store/query s "SELECT session_id,COUNT(*) AS events FROM events GROUP BY session_id ORDER BY session_id" [])
      (throw (ex-info "Unknown record section" {:error/type :cli/arguments})))))

(defn chat!
  "Read controls while the shared session scheduler executes durable input."
  [host session-id extra]
  (let [controller (scheduler/open! host 1 1)
        writer *out* last-turn (atom nil)
        emit! (fn [value] (locking writer (binding [*out* writer] (prn value) (flush))))
        submit! (fn [explicit?]
                  (scheduler/queue!
                   controller session-id
                   (fn [signal]
                     (try
                       (let [result (scheduler/dispatch! host (if explicit? :resume :pump) session-id nil extra signal)
                             turn (get-in result [:state :turn/id])]
                         (when (and turn (not= turn @last-turn))
                           (reset! last-turn turn)
                           (emit! (select-keys result [:status :reason :reply :turns :completed-inputs]))))
                       (catch Exception e
                         (emit! {:status :failed :error (or (:error/type (ex-data e)) :host/failed)}))))))]
    (try
      (submit! false)
      (loop []
        (when-let [line (read-line)]
          (when-not (= "/quit" (str/trim line))
            (try
              (cond
                (str/blank? line) nil
                (= "/cancel" line) (emit! (scheduler/cancel! controller session-id))
                (= "/resume" line) (submit! true)
                (= "/pending" line) (emit! (app/pending-inputs host session-id))
                (= "/help" line)
                (emit! {:commands ["/steer TEXT (also the default)" "/queue TEXT" "/cancel" "/resume"
                                   "/pending" "/fork SESSION [EVENT-SEQ]" "/quit"]})
                (str/starts-with? line "/fork ")
                (let [[_ target seq-text & tail] (str/split (str/trim line) #"\s+")
                      through (when seq-text (parse-long seq-text))]
                  (when (or tail (not target) (and seq-text (not (pos-int? through))))
                    (throw (ex-info "Invalid fork arguments" {:error/type :cli/arguments})))
                  (emit! (app/fork! host session-id target through)))
                :else
                (let [follow-up? (str/starts-with? line "/queue ")
                      text (cond follow-up? (subs line 7)
                                 (str/starts-with? line "/steer ") (subs line 7)
                                 (str/starts-with? line "/") (throw (ex-info "Unknown chat command" {:error/type :cli/arguments}))
                                 :else line)]
                  (emit! (app/enqueue! host session-id text
                                      (assoc (select-keys extra [:limits :required-capabilities])
                                             :mode (if follow-up? :follow-up :steer))))
                  (submit! false)))
              (catch Exception e
                (emit! {:status :failed :error (or (:error/type (ex-data e)) :cli/arguments)})))
            (recur))))
      {:status :closed :pending (count (app/pending-inputs host session-id))}
      (finally
        (scheduler/cancel! controller session-id)
        (scheduler/close! controller)))))

(defn -main [& [action config-file session-id content plugin-id]]
  (try
    (when-not (and (#{"run" "resume" "chat" "enqueue" "pending" "cancel" "fork" "inspect" "list" "rollback" "uninstall"} action) config-file
                   (or (= "inspect" action) (string? session-id))
                   (or (not (#{"run" "enqueue" "fork" "rollback" "uninstall"} action)) (string? content)))
      (throw (ex-info "Usage: cli run CONFIG SESSION TEXT | chat CONFIG SESSION | enqueue CONFIG SESSION TEXT [steer|follow-up] | pending CONFIG SESSION | cancel CONFIG SESSION | fork CONFIG SOURCE TARGET [EVENT-SEQ] | resume CONFIG SESSION | inspect CONFIG | list CONFIG packages|evaluations|installations|sessions | rollback CONFIG SESSION REVISION [PLUGIN-ID] | uninstall CONFIG SESSION PLUGIN-ID"
                      {:error/type :cli/arguments})))
    (let [config (files/decode (files/read-bounded config-file 65536))
          mode (get config :events (if (get-in config [:provider :stream]) :text :none))
          on-event (observer mode *err*)
          extra (cond-> (select-keys config [:limits :required-capabilities]) on-event (assoc :on-event on-event))
          result
          (if (= "list" action)
            (records! config session-id)
            (let [host (app/open! config)]
              (try
                (case action
                  "inspect" (manager/inspect host (manager/capture! host) "runtime")
                  "chat" (chat! host session-id extra)
                  "enqueue" (app/enqueue! host session-id content
                                          (assoc (select-keys extra [:limits :required-capabilities])
                                                 :mode (keyword (or plugin-id "steer"))))
                  "pending" (app/pending-inputs host session-id)
                  "cancel" (app/cancel! host session-id)
                  "fork" (let [through (when plugin-id (parse-long plugin-id))]
                           (when (and plugin-id (not (pos-int? through)))
                             (throw (ex-info "Event sequence must be positive" {:error/type :cli/arguments})))
                           (app/fork! host session-id content through))
                  "run" (select-keys (app/run-task! host session-id content extra) [:status :reason :reply :turns])
                  "uninstall" (select-keys
                               (app/operate! host session-id {:action "uninstall" :plugin-id content
                                                             :expected-revision (:revision (manager/capture! host))} extra)
                               [:status :reason :result :turns])
                  "resume" (select-keys (if on-event (app/resume! host session-id {:on-event on-event})
                                          (app/resume! host session-id)) [:status :reason :reply :turns])
                  "rollback"
                  (let [target (parse-long content)]
                    (when-not (and target (not (neg? target)))
                      (throw (ex-info "Revision must be a nonnegative integer" {:error/type :cli/arguments})))
                    (select-keys
                     (app/operate! host session-id (cond-> {:action "rollback" :target-revision target
                                                           :expected-revision (:revision (manager/capture! host))}
                                                    plugin-id (assoc :plugin-id plugin-id)) extra)
                     [:status :reason :result :turns])))
                (finally (app/close! host)))))]
      (prn result)
      (when (= :failed (:status result)) (System/exit 1))
      (when (= :incomplete (:status result)) (System/exit 2)))
    (catch Exception e
      (binding [*out* *err*]
        (prn {:status :failed :error (or (:error/type (ex-data e)) :host/failed)}))
      (System/exit 1))))
