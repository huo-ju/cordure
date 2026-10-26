(require '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager])

(let [root (files/path (first *command-line-args*))
      database (.resolve root "continued-development/1/store/harness.sqlite")
      records (with-open [connection (DriverManager/getConnection (str "jdbc:sqlite:file:" database "?mode=ro"))
                          statement (.prepareStatement connection "SELECT data FROM events WHERE session_id='task' ORDER BY rowid")
                          rows (.executeQuery statement)]
                (loop [records []]
                  (if (.next rows)
                    (let [raw (.getString rows 1)]
                      (recur (conj records {:value (files/decode raw) :sha256 (files/sha256 raw)})))
                    records)))
      first-request (first (filter #(= :model/requested (get-in % [:value :event/type])) records))
      description (some #(when (= "exec" (get-in % [:function :name]))
                           (get-in % [:function :description]))
                        (get-in first-request [:value :command :provider/request :body :tools]))
      _ (assert (and (string? description) (not (.contains description "/tmp"))))
      probe (first (filter #(= 249 (get-in % [:value :event/seq])) records))
      _ (assert (= :tool/result (get-in probe [:value :event/type])))
      _ (assert (= "exec" (get-in probe [:value :tool])))
      command (some #(when (= (get-in probe [:value :request/id])
                              (get-in % [:value :command :request/id]))
                       (get-in % [:value :command])) records)
      stdout (get-in probe [:value :result :stdout :text])
      _ (assert (and (= 0 (get-in probe [:value :result :exit_code]))
                     (.contains stdout "exit=1") (.contains stdout ":artifact/not-regular")))
      result {:case/id :continued-development :repetition 1 :phase 2
              :first-model-request-event-seq (get-in first-request [:value :event/seq])
              :first-model-request-sha256 (:sha256 first-request)
              :advertised-exec-description description
              :probe-event-seq 249 :probe-event-sha256 (:sha256 probe)
              :argv (get-in command [:arguments :argv])
              :outer-shell-exit 0 :probe-stdout stdout
              :interpretation "The shell reports each CLI exit explicitly. Valid invocations fail because their temporary config is not available in this new exec. The command sandbox mounts a fresh /tmp on every invocation."}]
  (println (json/write-str result :escape-slash false))
  (shutdown-agents))
