(require '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager]
        '[java.time Instant])

(let [[cohort-directory output] *command-line-args*
      database (str cohort-directory "/checker-lifecycle/2/store/harness.sqlite")
      event (with-open [connection (DriverManager/getConnection
                                    (str "jdbc:sqlite:file:" database "?mode=ro"))
                        statement (.prepareStatement connection
                                                     "SELECT data FROM events WHERE session_id='task' AND seq=34")
                        result (.executeQuery statement)]
              (assert (.next result) "Expected completed model event")
              (files/decode (.getString result 1)))
      response (:response event)
      metadata (:provider/metadata response)
      usage (:usage metadata)
      evidence {:observed-at (str (Instant/now))
                :case "checker-lifecycle" :repetition 2 :session "task" :event-seq 34
                :event-sha256 (files/digest event)
                :elapsed-ms (:elapsed-ms metadata)
                :usage (select-keys usage [:prompt_tokens :completion_tokens :total_tokens])
                :response-type (:type response)
                :tools (mapv :tool (:calls response))
                :method "read-only SQLite observation; elapsed time includes queueing and generation"
                :model-rerun false :original-results-unchanged true}]
  (assert (= :model/result (:event/type event)))
  (assert (= :tool-calls (:type response)))
  (assert (= 65244 (:completion_tokens usage)))
  (assert (= 2878681 (:elapsed-ms metadata)))
  (files/write-new! (files/path output) (str (json/write-str evidence :escape-slash false) "\n"))
  (println (json/write-str evidence :escape-slash false)))
(shutdown-agents)
