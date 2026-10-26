(ns ca.jhuo.harness.cli
  "Headless command line for the P2 host; config is trusted local EDN."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.store :as store]))

(defn- command-rows! [s session-id]
  ;; Read-only projection of the commands table. Model-request commands carry
  ;; no :tool key, so their :tool stays nil. Sorting by :id is stable.
  (mapv (fn [{:keys [id session_id status attempt data]}]
          {:id id :session_id session_id :status (keyword status)
           :attempt attempt :tool (:tool (files/decode data))})
        (sort-by :id
                 (if session-id
                   (store/query s "SELECT id,session_id,status,attempt,data FROM commands WHERE session_id=?" [session-id])
                   (store/query s "SELECT id,session_id,status,attempt,data FROM commands" [])))))

(defn- records! [config section session-id]
  ;; Store inspection remains available even if the recorded host build cannot
  ;; be rebuilt. It never loads candidates or initializes a model/worker.
  (with-open [s (store/open! (:directory config))]
    (case section
      "packages" (store/records s :packages)
      "evaluations" (store/records s :evaluations)
      "installations" (mapv (comp files/decode :data)
                            (store/query s "SELECT data FROM installations ORDER BY revision" []))
      "sessions" (store/query s "SELECT session_id,COUNT(*) AS events FROM events GROUP BY session_id ORDER BY session_id" [])
      "commands" (command-rows! s session-id)
      (throw (ex-info "Unknown record section" {:error/type :cli/arguments})))))

(defn -main [& [action config-file session-id content plugin-id]]
  (try
    (when-not (and (#{"run" "resume" "inspect" "list" "rollback"} action) config-file
                   (or (= "inspect" action) (string? session-id))
                   (or (not (#{"run" "rollback"} action)) (string? content))
                   (or (not= "list" action) (not= "commands" session-id)
                       (nil? content) (string? content)))
      (throw (ex-info "Usage: cli run CONFIG SESSION TEXT | resume CONFIG SESSION | inspect CONFIG | list CONFIG packages|evaluations|installations|sessions | list CONFIG commands [SESSION] | rollback CONFIG SESSION REVISION [PLUGIN-ID]"
                      {:error/type :cli/arguments})))
    (let [config (files/decode (files/read-bounded config-file 65536))
          extra (select-keys config [:limits :required-capabilities])
          result
          (if (= "list" action)
            (records! config session-id content)
            (let [host (app/open! config)]
              (try
                (case action
                  "inspect" (manager/inspect host (manager/capture! host) "runtime")
                  "run" (select-keys (app/run-task! host session-id content extra) [:status :reason :reply :turns])
                  "resume" (select-keys (app/resume! host session-id) [:status :reason :reply :turns])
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
