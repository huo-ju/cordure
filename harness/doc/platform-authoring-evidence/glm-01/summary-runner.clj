(require '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.schema :as schema]
         '[clojure.java.io :as io]
         '[clojure.pprint :as pprint])

(defn raw-calls [observations]
  (mapv (fn [[_ fields]]
          {:tool (:name fields) :call/id (:id fields)
           :arguments (try (schema/read-json (:arguments fields))
                           (catch Exception _ (:arguments fields)))})
        (reduce (fn [calls call]
                  (let [index (:index call)]
                    (-> calls
                        (update-in [index :id] str (:id call))
                        (update-in [index :name] str (get-in call [:function :name]))
                        (update-in [index :arguments] str (get-in call [:function :arguments])))))
                (sorted-map)
                (mapcat #(get-in % [:delta :tool_calls]) observations))))

(let [archive (first *command-line-args*)
      read-data (fn [relative] (files/decode (slurp (io/file archive relative))))
      events (:events (read-data "sessions/build.edn"))
      records (read-data "records.edn")
      audit (read-data "audit.edn")
      deltas (group-by :request/id (filter #(= :model/delta (:event/type %)) (read-data "build-observations.edn")))
      raw-call-checks
      (mapv (fn [event]
              (let [calls (get-in event [:response :calls])
                    same? (= calls (raw-calls (get deltas (:request/id event))))]
                (assert same? (str "Raw streamed calls differ from model result: " (:request/id event)))
                {:request/id (:request/id event) :calls (count calls) :matches-model-result? same?}))
            (filter #(and (= :model/result (:event/type %)) (seq (get-in % [:response :calls]))) events))
      results (into {} (map (juxt :command/id identity)
                            (filter #(#{:tool/result :tool/failed :model/result :model/failed} (:event/type %)) events)))
      saves (filter #(and (= :tool/requested (:event/type %))
                           (= "save_package" (get-in % [:command :arguments :action]))) events)
      summaries (filter #(and (= :model/requested (:event/type %))
                               (= :context/summary (get-in % [:command :purpose]))) events)
      report
      {:kind :session-effects-acceptance-summary
       :raw-streamed-call-checks raw-call-checks
       :usage (:usage audit)
       :stages (into (sorted-map)
                     (for [name ["build" "sessions" "reuse" "grade"]
                           :when (.isFile (io/file archive (str name ".edn")))]
                       [name (select-keys (read-data (str name ".edn"))
                                          [:status :accepted? :passed? :passed :total :packages-before :packages-after])]))
       :save-attempts
       (mapv (fn [event]
               (let [command (:command event) result (get results (:command/id command))]
                 {:command/id (:command/id command)
                  :plugin-id (get-in command [:arguments :manifest :plugin-id])
                  :tool-name (get-in command [:arguments :manifest :tool-name])
                  :package-id (get-in result [:result :package-id])
                  :error (or (get-in result [:result :error]) (:error result))})) saves)
       :packages
       (mapv (fn [package]
               (merge (select-keys package [:package-id :source-sha256])
                      (select-keys (:manifest package) [:plugin-id :tool-name :kind :effects]))) (:packages records))
       :evaluations
       (mapv #(select-keys % [:id :decision :passed :total :failures :validation-level :independent-task-validation])
             (:evaluations records))
       :build-model-purposes
       (frequencies (map #(or (get-in % [:command :purpose]) :ordinary)
                         (filter #(= :model/requested (:event/type %)) events)))
       :build-event-types (frequencies (map :event/type events))
       :summaries
       (mapv (fn [event]
               (let [command (:command event) result (get results (:command/id command))
                     response (or (:response result) (get-in result [:error :details :rejected-response]))]
                 {:command/id (:command/id command)
                  :selection (select-keys (:context/selection command)
                                          [:fragment-offset :fragment-through :more? :summary-max-bytes])
                  :result (:event/type result)
                  :output-bytes (when (string? (:content response))
                                  (alength (files/utf8 (:content response))))
                  :error (some-> (:error result) (select-keys [:code :details]))})) summaries)}]
  (files/write-new! (.toPath (io/file archive "acceptance-summary.edn"))
                    (with-out-str (pprint/pprint report)))
  (pprint/pprint (-> report
                    (dissoc :summaries :evaluations :save-attempts)
                    (assoc :save-attempt-count (count saves)
                           :save-error-count (count (filter :error (:save-attempts report)))
                           :summary-count (count summaries)))))
