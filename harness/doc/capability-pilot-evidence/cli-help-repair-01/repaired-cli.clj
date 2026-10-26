(ns ca.jhuo.harness.cli
  "Headless command line for the P2 host; config is trusted local EDN."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str]))

(def ^:private commands
  "Every command the CLI accepts, its positional arguments and their arity."
  {"run" {:arguments "CONFIG SESSION TEXT" :min 3 :max 3}
   "resume" {:arguments "CONFIG SESSION" :min 2 :max 2}
   "inspect" {:arguments "CONFIG" :min 1 :max 1}
   "list" {:arguments "CONFIG packages|evaluations|installations|sessions" :min 2 :max 2}
   "rollback" {:arguments "CONFIG SESSION REVISION [PLUGIN-ID]" :min 3 :max 4}})

(def ^:private help-flags #{"help" "--help" "-h"})

(def help-text
  (str/join
   \newline
   ["Usage: cli COMMAND [ARGS]"
    ""
    "Commands:"
    "  run CONFIG SESSION TEXT"
    "      Run one task turn with TEXT in SESSION."
    "  resume CONFIG SESSION"
    "      Continue the unfinished task recorded in SESSION."
    "  inspect CONFIG"
    "      Print the active runtime bundle with packages and evaluations."
    "  list CONFIG packages|evaluations|installations|sessions"
    "      Print recorded store facts without opening the host."
    "  rollback CONFIG SESSION REVISION [PLUGIN-ID]"
    "      Install a prior revision; PLUGIN-ID limits it to one plugin."
    "  help"
    "      Print this help and exit 0."
    ""
    "Options:"
    "  -h, --help"
    "      Print this help and exit 0."
    ""
    "CONFIG is a trusted local EDN file. help and --help print this text"
    "without reading CONFIG, model credentials or worker services."]))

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

(defn- usage-error [message]
  (throw (ex-info message {:error/type :cli/arguments})))

(defn- command-usage [action]
  (str "cli " action " " (get-in commands [action :arguments])))

(defn parse-arguments!
  "Validate command arity and return the positional arguments. Argument
  problems raise :cli/arguments so the caller can print a readable diagnostic."
  [args]
  (let [action (first args)]
    (cond
      (nil? action)
      (usage-error "Missing command. Run `cli help` to list the available commands.")

      (not (contains? commands action))
      (usage-error (str "Unknown command " (pr-str action)
                        ". Run `cli help` to list the available commands."))

      :else
      (let [{:keys [min max]} (commands action)
            rest-args (vec (rest args))
            actual (count rest-args)]
        (when (< actual min)
          (usage-error (str "Command " (pr-str action) " is missing arguments. Usage: "
                            (command-usage action))))
        (when (> actual max)
          (usage-error (str "Command " (pr-str action) " received " (- actual max)
                            " unexpected argument(s): "
                            (str/join " " (map pr-str (subvec rest-args max)))
                            ". Usage: " (command-usage action))))
        (let [[config-file session-id content plugin-id] rest-args]
          {:action action :config-file config-file :session-id session-id
           :content content :plugin-id plugin-id})))))

(defn- run-command [config action session-id content plugin-id]
  (let [extra (select-keys config [:limits :required-capabilities])]
    (if (= "list" action)
      (records! config session-id)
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
               (app/operate! host session-id
                             (cond-> {:action "rollback" :target-revision target
                                      :expected-revision (:revision (manager/capture! host))}
                               plugin-id (assoc :plugin-id plugin-id))
                             extra)
               [:status :reason :result :turns])))
          (finally (app/close! host)))))))

(defn invoke
  "Run the CLI for args and return the process exit code. Printing help never
  reads a config file, so it works without configuration or credentials."
  [args]
  (try
    (if (contains? help-flags (first args))
      (do (println help-text) (flush) 0)
      (let [{:keys [action config-file session-id content plugin-id]} (parse-arguments! args)
            config (files/decode (files/read-bounded config-file 65536))
            result (run-command config action session-id content plugin-id)]
        (prn result)
        (flush)
        (cond
          (= :failed (:status result)) 1
          (= :incomplete (:status result)) 2
          :else 0)))
    (catch Exception e
      (binding [*out* *err*]
        (if (= :cli/arguments (:error/type (ex-data e)))
          (do (println (str "Error: " (ex-message e)))
              (println)
              (println help-text)
              (println)
              (prn {:status :failed :error :cli/arguments}))
          (prn {:status :failed :error (or (:error/type (ex-data e)) :host/failed)})))
      (flush)
      1)))

(defn -main [& args]
  (let [code (invoke args)]
    (flush)
    (when-not (zero? code) (System/exit code))))
