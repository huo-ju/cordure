(require '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager])

(let [root (files/path (first *command-line-args*))
      observations
      (mapv
       (fn [[repetition sequence-number]]
         (let [database (.resolve root (str "continued-development/" repetition "/store/harness.sqlite"))]
           (with-open [connection (DriverManager/getConnection (str "jdbc:sqlite:file:" database "?mode=ro"))
                       statement (.prepareStatement connection "SELECT data FROM events WHERE session_id='task' ORDER BY rowid")
                       rows (.executeQuery statement)]
             (loop []
               (when-not (.next rows)
                 (throw (ex-info "Expected recorded response not found" {:repetition repetition :event-seq sequence-number})))
               (let [raw (.getString rows 1) event (files/decode raw)]
                 (if (= sequence-number (:event/seq event))
                   (do
                     (assert (= :model/result (:event/type event)))
                     {:case/id :continued-development :repetition repetition
                      :event-seq sequence-number :raw-event-sha256 (files/sha256 raw)
                      :elapsed-ms (get-in event [:response :provider/metadata :elapsed-ms])
                      :usage (select-keys (get-in event [:response :provider/metadata :usage])
                                          [:prompt_tokens :completion_tokens :total_tokens])})
                   (recur)))))))
       [[1 201] [2 199]])]
  (println (json/write-str {:source-directory (str root)
                           :observations observations
                           :interpretation "Elapsed time includes server queueing; output token counts do not isolate reasoning tokens."}
                          :escape-slash false))
  (shutdown-agents))
