(ns ca.jhuo.cordure.reducer
  "Pure application reducers, immutable state roots, checkpoints and migrations."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.root :as root]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io FileOutputStream OutputStreamWriter BufferedWriter
                    RandomAccessFile)
           (java.nio.charset StandardCharsets)
           (java.util Base64)
           (java.util.concurrent.atomic AtomicLong)))

(def state-modes
  #{:derived :activation-local :versioned :shared-compatible :migrate :retain})

(defn validate-state-plan! [plan]
  (doseq [key [:state/domain :mode :schema :read-compat :write-compat
               :migration :rollback-policy :fencing]]
    (when-not (contains? plan key)
      (throw (ex-info "State plan is incomplete"
                      {:error/type :state-plan/incomplete :missing key}))))
  (when-not (contains? state-modes (:mode plan))
    (throw (ex-info "Unknown state mode"
                    {:error/type :state-plan/mode :mode (:mode plan)})))
  (when (and (= :migrate (:mode plan)) (nil? (:migration plan)))
    (throw (ex-info "Migrating state requires a pinned Migration id"
                    {:error/type :state-plan/migration})))
  (when-not (and (set? (:read-compat plan)) (set? (:write-compat plan)))
    (throw (ex-info "State compatibility declarations must be sets"
                    {:error/type :state-plan/compatibility})))
  (when-not (contains? #{:none :required} (:fencing plan))
    (throw (ex-info "Unknown State fencing mode"
                    {:error/type :state-plan/fencing :fencing (:fencing plan)})))
  (when-not (contains? #{:read-newer :select-root :migrate-back :reject}
                       (:rollback-policy plan))
    (throw (ex-info "Unknown State rollback policy"
                    {:error/type :state-plan/rollback
                     :rollback-policy (:rollback-policy plan)})))
  plan)

(defn reduce-event [state-root reducer coeffects event]
  (canonical/assert-edn! coeffects :coeffects)
  (canonical/assert-edn! event :application-event)
  (let [current (:root/content state-root)
        output (reducer current coeffects event)
        _ (canonical/assert-edn! output :reducer-output)
        next-root (root/make-root :application-state
                                  (:root/schema state-root)
                                  (:state output)
                                  [(:root/id state-root)])]
    {:previous-root state-root
     :next-root next-root
     :facts (vec (:facts output))
     :commands (vec (:commands output))
     :outbox (vec (:outbox output))}))

(defprotocol AppEventLog
  (app-event-log-id [log])
  (append-app-event! [log event])
  (read-app-events [log from-offset]))

(defrecord ApplicationLog [log-id events]
  AppEventLog
  (app-event-log-id [_] log-id)
  (append-app-event! [_ event]
    (canonical/assert-edn! event :application-event)
    (let [offset (count @events)
          semantic (assoc event :event/offset offset)
          stored (assoc semantic :event/id
                        (or (:event/id event)
                            (canonical/content-id :application-event semantic)))]
      (swap! events conj stored)
      stored))
  (read-app-events [_ from-offset]
    (subvec @events (min from-offset (count @events)))))

(defonce ^:private memory-log-sequence (AtomicLong. 0))

(defn application-log
  ([] (application-log
       (canonical/content-id :application-log
                             {:storage :memory
                              :runtime-sequence (.incrementAndGet
                                                 memory-log-sequence)})))
  ([log-id]
   (canonical/assert-strict-edn! log-id :application-log-id)
   (->ApplicationLog log-id (atom []))))

(defn append-event! [log event]
  (append-app-event! log event))

(defn- encode-app-frame [event]
  (let [payload (.getBytes (pr-str event) StandardCharsets/UTF_8)]
    (str (canonical/sha256 event) " "
         (.encodeToString (Base64/getEncoder) payload) "\n")))

(defn- decode-app-frame [line]
  (try
    (let [[checksum encoded] (str/split line #" " 2)
          payload (String. (.decode (Base64/getDecoder) encoded)
                           StandardCharsets/UTF_8)
          event (edn/read-string payload)]
      (when (= checksum (canonical/sha256 event)) event))
    (catch Exception _ nil)))

(defn- load-app-events [file]
  (if-not (.exists file)
    []
    (with-open [input (RandomAccessFile. file "rw")]
      (loop [events [] expected 0 valid-bytes 0]
        (if-let [line (.readLine input)]
          (let [event (decode-app-frame line)]
            (if (and event (= expected (:event/offset event)))
              (recur (conj events event) (inc expected) (.getFilePointer input))
              (do (.setLength input valid-bytes) events)))
          events)))))

(defrecord FileApplicationLog [path events lock]
  AppEventLog
  (app-event-log-id [_]
    (canonical/content-id :application-log
                          {:storage :file
                           :path (.getCanonicalPath (io/file path))}))
  (append-app-event! [_ event]
    (locking lock
      (canonical/assert-edn! event :application-event)
      (let [semantic (assoc event :event/offset (count @events))
            stored (assoc semantic :event/id
                          (or (:event/id event)
                              (canonical/content-id :application-event semantic)))]
        (with-open [stream (FileOutputStream. (io/file path) true)
                    writer (BufferedWriter.
                            (OutputStreamWriter. stream StandardCharsets/UTF_8))]
          (.write writer (encode-app-frame stored))
          (.flush writer)
          (.sync (.getFD stream)))
        (swap! events conj stored)
        stored)))
  (read-app-events [_ from-offset]
    (subvec @events (min from-offset (count @events)))))

(defn file-application-log [path]
  (let [file (io/file path)
        _ (some-> (.getParentFile file) .mkdirs)
        events (load-app-events file)]
    (->FileApplicationLog path (atom events) (Object.))))

(defn replay-events [initial-root reducer events]
  (reduce (fn [state-root event]
            (:next-root (reduce-event state-root reducer
                                      (:coeffects event) (:event event))))
          initial-root events))

(defn migrate-root [old-root migration state-plan]
  (validate-state-plan! state-plan)
  (when-not (contains? (:read-compat state-plan) (:root/schema old-root))
    (throw (ex-info "Migration cannot read old schema"
                    {:error/type :migration/incompatible})))
  (let [migrated (migration (:root/content old-root))]
    (canonical/assert-edn! migrated :migration-result)
    (root/make-root :application-state (:schema state-plan) migrated
                    [(:root/id old-root)])))

(defn write-allowed? [state-plan writer-schema writer-fence current-fence]
  (and (contains? (:write-compat (validate-state-plan! state-plan)) writer-schema)
       (or (= :none (:fencing state-plan))
           (= writer-fence current-fence))))

(defn checkpoint [id state-root event-offset program-id created-at]
  (let [checkpoint {:checkpoint/id id :state/root (:root/id state-root)
                    :state state-root :event/offset event-offset
                    :program/id program-id :schema (:root/schema state-root)
                    :created-at created-at}]
    (assoc checkpoint :checkpoint/hash (canonical/sha256 checkpoint))))

(defrecord ReducerRuntime [root-store event-log authority-id domains lock])

(defn reducer-runtime
  ([root-store event-log]
   (reducer-runtime root-store event-log (app-event-log-id event-log)))
  ([root-store event-log authority-id]
   (canonical/assert-strict-edn! authority-id :application-authority-id)
   (->ReducerRuntime root-store event-log authority-id (atom {}) (Object.))))

(defn application-authority-id [runtime]
  (:authority-id runtime))

(declare domain-root)

(defn register-domain!
  ([runtime domain reducer state-plan initial-root writer-fence]
   (register-domain! runtime domain reducer state-plan initial-root writer-fence {}))
  ([runtime domain reducer state-plan initial-root writer-fence ownership]
   (validate-state-plan! state-plan)
   (root/put-root! (:root-store runtime) initial-root)
   (let [registration-id
         (canonical/content-id
          :reducer-domain-registration
          {:application/authority-id (:authority-id runtime)
           :application-log/id (app-event-log-id (:event-log runtime))
           :domain domain
           :state-plan state-plan
           :initial-root/id (:root/id initial-root)
           :writer-fence writer-fence
           :ownership (select-keys ownership [:generation/id :activation/id
                                               :component/id])})]
   (swap! (:domains runtime) assoc domain
          (merge {:reducer reducer :state-plan state-plan
                  :root/id (:root/id initial-root) :writer-fence writer-fence
                  :last-input-offset -1 :status :ready
                  :registration/id registration-id}
                 (select-keys ownership [:generation/id :activation/id
                                         :component/id])))
   domain)))

(defn delivery-authority
  "Returns the durable authority pinned into a Command result target. A second
   ReducerRuntime/AppEventLog cannot consume that target unless it is the same
   declared application authority and exact domain registration."
  [runtime domain]
  (let [registration (get @(:domains runtime) domain)]
    (when-not registration
      (throw (ex-info "Reducer domain is not registered"
                      {:error/type :reducer/domain-missing :domain domain})))
    {:application/authority-id (:authority-id runtime)
     :application-log/id (app-event-log-id (:event-log runtime))
     :domain/registration-id (:registration/id registration)}))

(defn retire-domain!
  "Applies State Mode semantics when its owning Activation/Generation retires.
   Root bytes remain immutable and are reclaimed only by Root Store reachability
   GC; this function changes authoritative domain ownership and retention state."
  [runtime domain reason]
  (let [runtime-lock (:lock runtime)]
    (locking runtime-lock
      (let [{:keys [state-plan root/id] :as registration}
            (get @(:domains runtime) domain)]
        (when-not registration
          (throw (ex-info "Reducer domain is not registered"
                          {:error/type :reducer/domain-missing :domain domain})))
        (let [mode (:mode state-plan)
              action
              (case mode
                :activation-local :discarded
                :derived :invalidated
                :versioned :retained-version
                :migrate :retained-migration-root
                :shared-compatible :detached-shared
                :retain :retained-authoritative)]
          (append-app-event! (:event-log runtime)
                             {:event/type :application/domain-retired
                              :domain domain :mode mode :root/id id
                              :action action :reason reason})
          (cond
            (= :activation-local mode)
            (swap! (:domains runtime) dissoc domain)

            (= :derived mode)
            (swap! (:domains runtime) update domain assoc
                   :status :invalidated :generation/id nil :activation/id nil)

            (contains? #{:versioned :migrate} mode)
            (swap! (:domains runtime) update domain assoc
                   :status :retained :generation/id nil :activation/id nil)

            (contains? #{:shared-compatible :retain} mode)
            (swap! (:domains runtime) update domain assoc
                   :generation/id nil :activation/id nil))
          {:domain domain :mode mode :action action :root/id id})))))

(defn retire-generation-state!
  [runtime generation-id reason]
  (into {}
        (for [[domain registration] @(:domains runtime)
              :when (= generation-id (:generation/id registration))]
          [domain (retire-domain! runtime domain reason)])))

(defn rederive-domain!
  "Publishes a freshly derived Root for an invalidated :derived State domain."
  [runtime domain derive authoritative-input]
  (let [registration (get @(:domains runtime) domain)]
    (when-not (and (= :derived (get-in registration [:state-plan :mode]))
                   (= :invalidated (:status registration)))
      (throw (ex-info "State domain is not an invalidated derived domain"
                      {:error/type :reducer/not-derived :domain domain})))
    (let [content (derive authoritative-input)
          _ (canonical/assert-edn! content :derived-state)
          previous (domain-root runtime domain)
          next-root (root/make-root :application-state
                                    (get-in registration [:state-plan :schema])
                                    content [(:root/id previous)])]
      (root/put-root! (:root-store runtime) next-root)
      (swap! (:domains runtime) update domain assoc
             :root/id (:root/id next-root) :status :ready)
      (append-app-event! (:event-log runtime)
                         {:event/type :application/domain-rederived
                          :domain domain :previous-root (:root/id previous)
                          :next-root (:root/id next-root)})
      next-root)))

(defn domain-root [runtime domain]
  (some->> (get-in @(:domains runtime) [domain :root/id])
           (root/get-root (:root-store runtime))))

(defn dispatch-event!
  "Durably records explicit coeffects and input, then advances one state Root."
  ([runtime domain coeffects event writer-schema writer-fence]
   (dispatch-event! runtime domain coeffects event writer-schema writer-fence nil))
  ([runtime domain coeffects event writer-schema writer-fence idempotency-key]
   (let [runtime-lock (:lock runtime)]
     (locking runtime-lock
       (let [{:keys [reducer state-plan] :as registration}
             (get @(:domains runtime) domain)]
         (when-not registration
           (throw (ex-info "Reducer domain is not registered"
                           {:error/type :reducer/domain-missing :domain domain})))
         (when (= :failed (:status registration))
           (throw (ex-info "Reducer domain requires recovery after a failed input"
                           {:error/type :reducer/domain-failed :domain domain})))
         (when-not (write-allowed? state-plan writer-schema writer-fence
                                   (:writer-fence registration))
           (throw (ex-info "Reducer write rejected by schema or fence"
                           {:error/type :reducer/write-rejected :domain domain})))
         (let [logged (read-app-events (:event-log runtime) 0)
               prior-input (when idempotency-key
                             (some #(when (and (= :application/input (:event/type %))
                                                (= domain (:domain %))
                                                (= idempotency-key
                                                   (:idempotency-key %))) %)
                                   logged))
               prior-advanced (when prior-input
                                (some #(when (and (= :application/state-advanced
                                                     (:event/type %))
                                                  (= (:event/offset prior-input)
                                                     (:input-offset %))) %) logged))]
           (if prior-advanced
             {:previous-root (root/get-root (:root-store runtime)
                                            (:previous-root prior-advanced))
              :next-root (root/get-root (:root-store runtime)
                                        (:next-root prior-advanced))
              :facts (:facts prior-advanced) :commands (:commands prior-advanced)
              :outbox (:outbox prior-advanced) :duplicate? true}
             (let [previous-root (if prior-input
                                   (root/get-root (:root-store runtime)
                                                  (:previous-root prior-input))
                                   (domain-root runtime domain))
                   stored-event (or prior-input
                                    (append-app-event!
                                     (:event-log runtime)
                                     {:event/type :application/input :domain domain
                                      :coeffects coeffects :event event
                                      :writer-schema writer-schema
                                      :writer-fence writer-fence
                                      :idempotency-key idempotency-key
                                      :previous-root (:root/id previous-root)}))]
               (try
                 (let [result (reduce-event previous-root reducer coeffects event)]
                   (root/put-root! (:root-store runtime) (:next-root result))
                   (swap! (:domains runtime) update domain assoc
                          :root/id (get-in result [:next-root :root/id])
                          :last-input-offset (:event/offset stored-event)
                          :status :ready)
                   (append-app-event! (:event-log runtime)
                                      {:event/type :application/state-advanced
                                       :domain domain
                                       :input-offset (:event/offset stored-event)
                                       :previous-root (get-in result [:previous-root :root/id])
                                       :next-root (get-in result [:next-root :root/id])
                                       :facts (:facts result)
                                       :commands (:commands result)
                                       :outbox (:outbox result)})
                   result)
                 (catch Exception error
                   (swap! (:domains runtime) assoc-in [domain :status] :failed)
                   (append-app-event! (:event-log runtime)
                                      {:event/type :application/reducer-failed
                                       :domain domain
                                       :input-offset (:event/offset stored-event)
                                       :error {:message (.getMessage error)}})
                   (throw error)))))))))))

(def ^:private delivery-receipt-keys
  #{:application-effect-receipt/id :application/authority-id
    :application-log/id :domain/registration-id :domain :delivery/id
    :input/event-id :input/offset :previous-root :next-root
    :writer/schema :writer/fence})

(defn delivery-receipt
  "Derives terminal effect evidence from the durable AppEventLog rather than
   trusting the caller's report. The receipt closes the exact input and
   state-advanced pair written by dispatch-event!."
  [runtime domain delivery-id writer-schema writer-fence]
  (let [authority (delivery-authority runtime domain)
        events (read-app-events (:event-log runtime) 0)
        input (some #(when (and (= :application/input (:event/type %))
                                (= domain (:domain %))
                                (= delivery-id (:idempotency-key %))) %)
                    events)
        advanced (when input
                   (some #(when (and (= :application/state-advanced
                                        (:event/type %))
                                     (= domain (:domain %))
                                     (= (:event/offset input)
                                        (:input-offset %))) %)
                         events))
        semantic (when (and input advanced)
                   (merge authority
                          {:domain domain :delivery/id delivery-id
                           :input/event-id (:event/id input)
                           :input/offset (:event/offset input)
                           :previous-root (:previous-root advanced)
                           :next-root (:next-root advanced)
                           :writer/schema writer-schema
                           :writer/fence writer-fence}))
        receipt (when semantic
                  (assoc semantic :application-effect-receipt/id
                         (canonical/content-id :application-effect-receipt
                                               semantic)))]
    (when-not (and receipt (= delivery-receipt-keys (set (keys receipt)))
                   (= writer-schema (:writer-schema input))
                   (= writer-fence (:writer-fence input)))
      (throw (ex-info "Application result effect has no exact durable receipt"
                      {:error/type :reducer/delivery-receipt-missing
                       :domain domain :delivery/id delivery-id})))
    receipt))

(defn checkpoint-domain
  [runtime domain checkpoint-id program-id created-at]
  (let [registration (get @(:domains runtime) domain)]
    (when-not registration
      (throw (ex-info "Reducer domain is not registered"
                      {:error/type :reducer/domain-missing :domain domain})))
    (checkpoint checkpoint-id (domain-root runtime domain)
                (:last-input-offset registration) program-id created-at)))

(defn dispatch-multiversion!
  "Dual-writes one logical event to multiple versioned domains at a shared,
   durable event watermark. All Reducers are evaluated before any Root pointer
   advances, so a Reducer failure publishes none of the candidate Roots."
  [runtime writes]
  (let [runtime-lock (:lock runtime)]
    (locking runtime-lock
      (doseq [{:keys [domain writer-schema writer-fence]} writes]
        (let [{:keys [state-plan] :as registration} (get @(:domains runtime) domain)]
          (when-not registration
            (throw (ex-info "Reducer domain is not registered"
                            {:error/type :reducer/domain-missing :domain domain})))
          (when (= :failed (:status registration))
            (throw (ex-info "Reducer domain requires recovery after a failed input"
                            {:error/type :reducer/domain-failed :domain domain})))
          (when-not (write-allowed? state-plan writer-schema writer-fence
                                    (:writer-fence registration))
            (throw (ex-info "Multi-version write rejected by schema or fence"
                            {:error/type :reducer/write-rejected :domain domain})))))
      (let [watermark (append-app-event!
                       (:event-log runtime)
                       {:event/type :application/multiversion-input
                        :writes (mapv #(select-keys % [:domain :coeffects :event
                                                       :writer-schema :writer-fence])
                                      writes)})
            results
            (try
              (mapv (fn [{:keys [domain coeffects event]}]
                      [domain
                       (reduce-event (domain-root runtime domain)
                                     (get-in @(:domains runtime) [domain :reducer])
                                     coeffects event)])
                    writes)
              (catch Exception error
                (append-app-event! (:event-log runtime)
                                   {:event/type :application/multiversion-failed
                                    :input-offset (:event/offset watermark)
                                    :domains (mapv :domain writes)
                                    :error {:message (.getMessage error)}})
                (throw error)))]
        (doseq [[_ result] results]
          (root/put-root! (:root-store runtime) (:next-root result)))
        (swap! (:domains runtime)
               (fn [domains]
                 (reduce (fn [state [domain result]]
                           (update state domain assoc
                                   :root/id (get-in result [:next-root :root/id])
                                   :last-input-offset (:event/offset watermark)
                                   :status :ready))
                         domains results)))
        (append-app-event! (:event-log runtime)
                           {:event/type :application/multiversion-advanced
                            :input-offset (:event/offset watermark)
                            :roots (into {} (map (fn [[domain result]]
                                                  [domain
                                                   (get-in result [:next-root :root/id])]))
                                         results)})
        {:event/watermark (:event/offset watermark)
         :results (into {} results)}))))

(defn restore-domain!
  "Rebuilds a domain from a checkpoint Root and authoritative input events.
   State-advanced records are audit data and are not folded as inputs."
  [runtime domain reducer state-plan checkpoint writer-fence]
  (let [initial-root (:state checkpoint)
        from-offset (inc (:event/offset checkpoint -1))]
    (when-not (= (:checkpoint/hash checkpoint)
                 (canonical/sha256 (dissoc checkpoint :checkpoint/hash)))
      (throw (ex-info "Application checkpoint checksum mismatch"
                      {:error/type :reducer/checkpoint-corrupt})))
    (register-domain! runtime domain reducer state-plan initial-root writer-fence)
    (let [logged-events (read-app-events (:event-log runtime) from-offset)
          failed-offsets
          (set (keep (fn [logged]
                       (when (or (and (= :application/reducer-failed
                                          (:event/type logged))
                                      (= domain (:domain logged)))
                                 (and (= :application/multiversion-failed
                                          (:event/type logged))
                                      (some #{domain} (:domains logged))))
                         (:input-offset logged)))
                     logged-events))
          inputs
          (mapcat (fn [logged]
                    (if (contains? failed-offsets (:event/offset logged))
                      []
                      (case (:event/type logged)
                        :application/input
                        (when (= domain (:domain logged)) [logged])

                        :application/multiversion-input
                        (for [write (:writes logged) :when (= domain (:domain write))]
                          (assoc write :event/offset (:event/offset logged)))

                        [])))
                  logged-events)
          final-root
          (reduce (fn [current input]
                    (let [result (reduce-event current reducer
                                               (:coeffects input) (:event input))]
                      (root/put-root! (:root-store runtime) (:next-root result))
                      (:next-root result)))
                  initial-root inputs)]
      (swap! (:domains runtime) update domain assoc
             :root/id (:root/id final-root)
             :last-input-offset (or (:event/offset (last inputs))
                                    (:event/offset checkpoint -1))
             :status (if (seq failed-offsets) :failed :ready))
      final-root)))

(defn commit-migration!
  "Atomically selects a successfully produced migration Root for a domain.
   The old Root remains stored and reachable through the new Root parent."
  [runtime domain migration new-state-plan]
  (let [registration (get @(:domains runtime) domain)
        old-root (domain-root runtime domain)]
    (when-not registration
      (throw (ex-info "Reducer domain is not registered"
                      {:error/type :reducer/domain-missing :domain domain})))
    (let [next-root (migrate-root old-root migration new-state-plan)]
      (root/put-root! (:root-store runtime) next-root)
      (swap! (:domains runtime) update domain assoc
             :root/id (:root/id next-root) :state-plan new-state-plan :status :ready)
      {:previous-root old-root :next-root next-root})))

(defn apply-rollback!
  "Applies an explicit State rollback policy independently of Program rollback."
  ([runtime domain target-root target-state-plan]
   (apply-rollback! runtime domain target-root target-state-plan nil))
  ([runtime domain target-root target-state-plan reverse-migration]
   (validate-state-plan! target-state-plan)
   (let [current (domain-root runtime domain)
         policy (:rollback-policy target-state-plan)
         select! (fn [selected action]
                   (root/put-root! (:root-store runtime) selected)
                   (swap! (:domains runtime) update domain assoc
                          :root/id (:root/id selected)
                          :state-plan target-state-plan :status :ready)
                   {:action action :previous-root current :selected-root selected})]
     (case policy
       :read-newer
       (if (contains? (:read-compat target-state-plan) (:root/schema current))
         (select! current :retained-newer-state)
         (throw (ex-info "Rolled-back code cannot read the newer State schema"
                         {:error/type :rollback/incompatible
                          :schema (:root/schema current)})))

       :select-root
       (if (contains? (:read-compat target-state-plan) (:root/schema target-root))
         (select! target-root :selected-historical-root)
         (throw (ex-info "Historical Root is not readable by rollback plan"
                         {:error/type :rollback/incompatible
                          :schema (:root/schema target-root)})))

       :migrate-back
       (if reverse-migration
         (select! (migrate-root current reverse-migration target-state-plan)
                  :reverse-migrated)
         (throw (ex-info "Rollback requires a pinned reverse Migration"
                         {:error/type :rollback/migration-missing})))

       :reject
       (throw (ex-info "State Plan forbids rollback"
                       {:error/type :rollback/rejected}))

       (throw (ex-info "Unknown State rollback policy"
                       {:error/type :rollback/policy :policy policy}))))))

(defn advance-writer-fence! [runtime domain new-fence]
  (swap! (:domains runtime)
         (fn [domains]
           (let [old (get-in domains [domain :writer-fence])]
             (when-not (> new-fence old)
               (throw (ex-info "Writer fence must increase"
                               {:error/type :reducer/fence-regression
                                :old old :new new-fence})))
             (assoc-in domains [domain :writer-fence] new-fence))))
  new-fence)
