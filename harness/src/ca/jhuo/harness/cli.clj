(ns ca.jhuo.harness.cli
  "Headless command line for the P2 host; config is trusted local EDN."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.store :as store]))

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

(defn -main [& [action config-file session-id content plugin-id]]
  (try
    (when-not (and (#{"run" "resume" "inspect" "list" "rollback"} action) config-file
                   (or (= "inspect" action) (string? session-id))
                   (or (not (#{"run" "rollback"} action)) (string? content)))
      (throw (ex-info "Usage: cli run CONFIG SESSION TEXT | resume CONFIG SESSION | inspect CONFIG | list CONFIG packages|evaluations|installations|sessions | rollback CONFIG SESSION REVISION [PLUGIN-ID]"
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
                  "run" (select-keys (app/run-task! host session-id content extra) [:status :reason :reply :turns])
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
