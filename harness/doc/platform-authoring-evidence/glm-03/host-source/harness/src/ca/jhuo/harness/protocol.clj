(ns ca.jhuo.harness.protocol
  "Pure command/result vocabulary shared by execution and publication.")

(defrecord ActivationResult [value receipt])

(defn error-value [e]
  {:error {:code (or (:error/type (ex-data e)) :adapter/failed)
           :details (select-keys (ex-data e) [:problems :reason :limit :actual-bytes :exit :status :diagnostic :provider/metadata
                                            :path :line :expected-version :actual-version :instructions
                                            :effect/step :effect/tool :effect/receipt])}})

(defn requested-event [command]
  {:event/id (str (:request/id command) "/requested")
   :event/type (case (:command/type command) :model/request :model/requested :tool/invoke :tool/requested)
   :command command})

(defn result-event [command result]
  (merge {:event/id (str (:request/id command) "/result")
          :command/id (:command/id command) :request/id (:request/id command)
          :attempt (:attempt command)}
         (case (:command/type command)
           :model/request {:event/type :model/result :response result}
           :tool/invoke
           (cond-> {:event/type :tool/result :tool (:tool command) :call/id (:call/id command)
                    :result (if (instance? ActivationResult result) (:value result) result)}
             (instance? ActivationResult result) (assoc :activation (:receipt result))))))

(defn failed-event [command e]
  (let [event (result-event command (error-value e))]
    (if (= :model/request (:command/type command))
      (-> event (dissoc :response) (assoc :event/type :model/failed :error (:error (error-value e))))
      event)))

(defn normalize-response [response max-calls]
  (let [response (if (= :tool-call (:type response))
                   {:type :tool-calls :calls [(select-keys response [:tool :call/id :arguments])]}
                   response)]
    (when-not
     (case (:type response)
       :final (string? (:content response))
       :tool-calls (let [calls (:calls response)]
                     (and (vector? calls) (<= 1 (count calls) max-calls)
                          (every? #(and (string? (:tool %)) (string? (:call/id %))
                                        (seq (:call/id %)) (contains? % :arguments)) calls)
                          (= (count calls) (count (distinct (map :call/id calls))))))
       false)
      (throw (ex-info "Invalid model response" {:error/type :model/invalid-response})))
    response))
