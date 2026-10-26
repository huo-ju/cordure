(require '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.store :as store]
         '[clojure.java.io :as io])

(defn read-data [root path] (files/decode (slurp (io/file root path))))
(defn write-data [root path data]
  (files/write-new! (files/path (io/file root path)) (files/encode data)))
(defn summarize [events]
  (let [requested (filter #(= :model/requested (:event/type %)) events)
        results (filter #(#{:model/result :model/failed} (:event/type %)) events)
        metadata (keep #(or (get-in % [:response :provider/metadata])
                            (get-in % [:error :details :provider/metadata])) results)
        usages (keep :usage metadata)]
    {:events (count events) :model-requests (count requested)
     :summary-requests (count (filter #(= :context/summary (get-in % [:command :purpose])) requested))
     :model-results (count (filter #(= :model/result (:event/type %)) results))
     :model-failures (mapv #(select-keys % [:event/seq :request/id :error])
                           (filter #(= :model/failed (:event/type %)) results))
     :usage-observed (count usages) :usage-missing (- (count results) (count usages))
     :usage (apply merge-with + usages)
     :provider-elapsed-ms (reduce + 0 (keep :elapsed-ms metadata))
     :tools (frequencies (keep #(when (= :tool/requested (:event/type %))
                                 (get-in % [:command :tool])) events))}))

(doseq [attempt ["01" "02"]]
  (let [root (str "target/context-stream-glm-" attempt)
        protocol (read-data root "protocol.edn")
        build-events (read-data root "build-events.edn")
        all-events (if (.exists (io/file root "all-events.edn")) (read-data root "all-events.edn") build-events)
        _ (when (= "02" attempt)
            (assert (= (:host-build-id protocol) (app/host-build-id "openai-compatible-v1"))))
        _ (assert (= build-events (subvec all-events 0 (count build-events))))
        observations (into (read-data root "build-observations.edn")
                           (if (.exists (io/file root "reuse-observations.edn"))
                             (read-data root "reuse-observations.edn") []))
        durable (filter :durable? observations)
        observed-sequences (map :event/seq durable)
        _ (assert (= (map :event/seq all-events) observed-sequences))
        audit {:attempt attempt :host-build-id (:host-build-id protocol)
               :build (summarize build-events)
               :reuse (when (> (count all-events) (count build-events))
                        (summarize (subvec all-events (count build-events))))
               :total (summarize all-events)
               :original-events-prefix-preserved? true
               :durable-observations-exactly-once? true
               :delta-events (count (filter #(= :model/delta (:event/type %)) observations))}]
    (with-open [s (store/open! (get-in protocol [:config :directory]))]
      (assert (= all-events (store/events s "session")))
      (write-data root "store-records.edn"
                  {:installation (store/active-installation s)
                   :packages (store/records s :packages)
                   :evaluations (store/records s :evaluations)
                   :commands (mapv #(-> % (update :data files/decode)
                                           (update :result (fn [r] (when r (files/decode r)))))
                                   (store/query s "SELECT * FROM commands ORDER BY rowid" []))
                   :continuations (store/continuations s "session")}))
    (write-data root "audit.edn" audit)
    (prn audit)))
