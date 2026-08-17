(ns ca.jhuo.cordure.coordinator
  "Single-writer coordinator: decide, durable append, evolve, then reply."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.telemetry :as telemetry]))

(defrecord Coordinator [journal state lock telemetry require-progress-contract?])

(defn restore-state
  ([journal] (restore-state journal (kernel/initial-state)))
  ([journal checkpoint]
   (restore-state journal checkpoint {} 1))
  ([journal checkpoint migrations current-event-version]
   (let [checkpoint-state (or (:state checkpoint) checkpoint)
         events (map #(journal/migrate-event migrations current-event-version %)
                     (mapcat :events
                             (journal/read-batches
                              journal (:journal/offset checkpoint-state 0) nil)))
         restored (reduce kernel/evolve checkpoint-state events)]
     (-> restored
         (assoc :journal/offset (journal/last-offset journal))
         (assoc :kernel/root (kernel/state-root
                              (assoc restored :journal/offset
                                     (journal/last-offset journal))))))))

(defn coordinator
  ([journal] (coordinator journal (kernel/initial-state)))
  ([journal checkpoint]
   (let [metrics (telemetry/telemetry)]
     (->Coordinator journal
                    (atom (telemetry/measure metrics :replay
                                             #(restore-state journal checkpoint)))
                    (Object.) metrics false)))
  ([journal checkpoint migrations current-event-version]
   (let [metrics (telemetry/telemetry)]
     (->Coordinator journal
                    (atom (telemetry/measure
                           metrics :replay
                           #(restore-state journal checkpoint migrations
                                           current-event-version)))
                    (Object.) metrics false))))

(defn require-progress-contract
  "Returns a Coordinator whose future admissions reject any Kernel snapshot
   containing an obligation without a finite exit. Used by production startup."
  [coordinator]
  (assoc coordinator :require-progress-contract? true))

(defn read-kernel-state [coordinator]
  @(:state coordinator))

(defn- submit-command-core!
  "Serializes one semantic command. A request key is an idempotency key."
  [coordinator command request-key]
  (let [coordinator-lock (:lock coordinator)]
    (locking coordinator-lock
    (if-let [prior-reply (or (some-> (journal/batch-by-request
                                      (:journal coordinator) request-key)
                                     :reply)
                             (get-in @(:state coordinator)
                                     [:request-tombstones request-key]))]
      prior-reply
      (let [state @(:state coordinator)
          {:keys [events reply]} (kernel/decide state command)
          events (conj (vec events)
                       {:event/type :request/committed
                        :request-key request-key :reply reply})
          events (mapv (fn [index event]
                         (assoc event
                                :event/id
                                (canonical/content-id :event
                                                      {:request-key request-key
                                                       :index index :event event})
                                :event/schema 1))
                       (range) events)
          validated-state (kernel/validate-next-state state command events)
          _ (when (:require-progress-contract? coordinator)
              (progress/assert-finite-exits! validated-state))
          batch {:batch/id (canonical/content-id
                            :batch {:request-key request-key :events events})
                 :request-key request-key
                 :expected-offset (journal/last-offset (:journal coordinator))
                 :events events
                 :reply reply}
          _ (checkpoint/reached! :command/validated
                                 {:command/type (:command/type command)
                                  :request-key request-key
                                  :batch/id (:batch/id batch)})
          {:keys [status batch]} (journal/append-batch! (:journal coordinator) batch)]
      (if (= status :duplicate)
        (:reply batch)
        (let [_ (checkpoint/reached! :journal/appended
                                     {:command/type (:command/type command)
                                      :request-key request-key
                                      :batch/id (:batch/id batch)
                                      :offset/to (:offset/to batch)})
              next-offset (:offset/to batch)
              next-state (-> validated-state
                             (assoc :journal/offset next-offset))
              next-state (assoc next-state :kernel/root (kernel/state-root next-state))]
          (reset! (:state coordinator) next-state)
          (checkpoint/reached! :kernel/state-published
                               {:command/type (:command/type command)
                                :request-key request-key
                                :kernel/root (:kernel/root next-state)})
          reply)))))))

(defn submit-command! [coordinator command request-key]
  (let [metric (case (:command/type command)
                 :generation/activate :cutover
                 :run/begin :begin-run
                 :generation/stage :generation-build
                 :coordinator-command)]
    (telemetry/measure (:telemetry coordinator) metric
                       #(submit-command-core! coordinator command request-key))))

(defn create-checkpoint! [coordinator checkpoint-id created-at schema-version]
  (let [state (read-kernel-state coordinator)]
    {:checkpoint/id checkpoint-id
     :kernel/root (:kernel/root state)
     :journal/offset (:journal/offset state)
     :created-at created-at
     :schema/version schema-version
     :state state}))
