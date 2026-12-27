(ns ca.jhuo.harness.services
  "Trusted host service factories with declared tool grants and explicit lifecycle.
  A service declaration is data; it does not grant access or evaluate plugin code."
  (:require [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.external-schema :as external-schema]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.mcp :as mcp]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.service-receipts :as receipts]
            [ca.jhuo.harness.store :as store]
            [clojure.data.json :as json]
            [clojure.set :as set])
  (:import [java.util UUID]
           [java.util.concurrent CompletionStage ExecutionException Future]))

(def built-in-types {"mcp" {:build-id "mcp-tools-2025-11-25-v1" :configure! mcp/configure! :open! mcp/open!}})
(defn- fail! [code] (throw (ex-info "Service operation rejected" {:error/type code})))
(defn- valid-name? [s] (and (string? s) (boolean (re-matches #"[A-Za-z][A-Za-z0-9_-]{0,63}" s))))
(defn- record-key [id] (str "platform.service/" id))
(def ^:private generation-prefix "platform.service.generation/")

(defn- unit-name [id generation]
  (str "cordure-service-" (files/digest [id generation]) ".service"))

(defn- reachable [roots successors]
  (loop [pending (seq roots) seen #{}]
    (if-let [node (first pending)]
      (if (contains? seen node)
        (recur (next pending) seen)
        (recur (concat (successors node) (next pending)) (conj seen node)))
      seen)))

(defn- tool-names? [tools]
  (and (vector? tools) (<= (count tools) 256)
       (every? #(and (string? %) (<= 1 (count %) 128)) tools)
       (= (count tools) (count (distinct tools)))))

(defn configure! [options types]
  (when-not (and (map? options) (= #{:declarations :grants} (set (keys options)))
                 (vector? (:declarations options)) (<= (count (:declarations options)) 32)
                 (map? (:grants options)))
    (fail! :service/config))
  (let [declarations
        (mapv
         (fn [{:keys [id type spec] :as declaration}]
           (let [factory (get types type)]
             (when-not (and (#{#{:id :type :spec} #{:id :type :spec :dependencies}} (set (keys declaration)))
                            (valid-name? id) (string? type) (map? spec)
                            (map? factory) (string? (:build-id factory)) (seq (:build-id factory))
                            (fn? (:configure! factory)) (fn? (:open! factory)))
               (fail! :service/declaration))
             (assoc declaration :spec ((:configure! factory) spec) :factory-build-id (:build-id factory))))
         (:declarations options))
        ids (set (map :id declarations))]
    (when-not (and (= (count ids) (count declarations)) (set/subset? (set (keys (:grants options))) ids))
      (fail! :service/config))
    (doseq [[id grant] (:grants options)]
      (when-not (and (contains? ids id) (map? grant) (= #{:tools} (set (keys grant)))
                     (tool-names? (:tools grant)))
        (fail! :service/grant)))
    (let [dependencies (into {} (map (juxt :id :dependencies)) declarations)]
      (doseq [declaration declarations :when (contains? declaration :dependencies)
              :let [providers (:dependencies declaration)]]
        (when-not (and (map? providers)
                       (every? (fn [[provider tools]]
                                 (and (contains? (:grants options) provider)
                                      (tool-names? tools)
                                      (set/subset? (set tools) (set (get-in options [:grants provider :tools])))))
                               providers))
          (fail! :service/dependency)))
      (doseq [[id providers] dependencies]
        (when (contains? (reachable (keys providers) #(keys (get dependencies %))) id)
          (fail! :service/dependency-cycle))))
    (let [config {:declarations declarations :grants (:grants options)}]
      (schema/json-value config)
      config)))

(defn open!
  "Restore lifecycle records without starting services or repeating calls."
  [s config types]
  (doseq [{:keys [type factory-build-id]} (:declarations config)]
    (when-not (= factory-build-id (get-in types [type :build-id])) (fail! :service/factory-identity)))
  (let [journal (store/query s "SELECT key,data FROM meta WHERE key LIKE ?" [(str generation-prefix "%")])
        previous (keep (fn [{:keys [id]}]
                         (let [record (store/meta-value s (record-key id))]
                           (when (or (:cleanup-pending record)
                                     (contains? #{"starting" "running" "stopping"} (:status record)))
                             record)))
                       (:declarations config))
        generations (mapv (fn [{:keys [key data]}]
                            (let [{:keys [id generation unit] :as record} (files/decode data)]
                              (when-not (and (valid-name? id) (string? generation)
                                             (= key (str generation-prefix generation))
                                             (= unit (unit-name id generation)))
                                (fail! :service/identity))
                              record))
                          journal)
        units (into #{} (keep :unit) (into generations previous))]
    (doseq [unit units]
      (when-not (and (string? unit) (re-matches #"cordure-service-[0-9a-f]{64}\.service" unit))
        (fail! :service/identity))
      (containment/ensure-stopped! unit (containment/launcher-environment)))
    (store/transaction!
     s (fn [s]
         (doseq [{:keys [key]} journal] (store/execute! s "DELETE FROM meta WHERE key=?" [key]))
         (doseq [{:keys [id] :as record} previous]
           (store/set-meta! s (record-key id) (assoc (dissoc record :cleanup-pending)
                                                    :status "interrupted" :reason "host-restarted"))))))
  ;; All graph and handle-table mutations hold this mutex. Factory code and
  ;; settlement waits run outside it, including calls made during cleanup.
  {:store s :config config :types types :mutex (Object.)
   :lifecycle (atom {:open? true :current {} :latest {} :generations {} :operations 0})
   :handles (atom {}) :shutdown (promise) :operations-drained (promise)})

(defn- declaration! [runtime id]
  (or (first (filter #(= id (:id %)) (get-in runtime [:config :declarations]))) (fail! :service/not-found)))

(defn- public-status [runtime declaration record connected?]
  (merge (select-keys declaration [:id :type :factory-build-id :dependencies]) record
         {:granted-tools (get-in runtime [:config :grants (:id declaration) :tools] [])
          :connected (boolean connected?)}))

(defn status [{:keys [store mutex lifecycle handles] :as runtime} id]
  (let [declaration (declaration! runtime id)
        [record alive?] (locking mutex
                          (let [state @lifecycle
                                generation (get-in state [:latest id])]
                            [(or (get-in state [:generations generation :record])
                                 (store/meta-value store (record-key id))
                                 {:id id :status "stopped"})
                             (get-in @handles [(get-in state [:current id]) :handle :alive?])]))]
    (public-status runtime declaration record (and alive? (alive?)))))

(defn list-services [runtime]
  (mapv (fn [{:keys [id]}]
          (let [record (status runtime id)]
            (assoc (dissoc record :tools :granted-tools)
                   :tool-count (count (:tools record)) :grant-count (count (:granted-tools record)))))
        (get-in runtime [:config :declarations])))

(defn- compile-tools! [runtime id handle]
  (let [tools (:tools handle) grants (get-in runtime [:config :grants id :tools])
        by-name (into {} (map (juxt :name identity) tools))]
    (when-not (and (vector? tools) (<= (count tools) 256) (= (count tools) (count by-name))
                   (every? #(get by-name %) grants)
                   (every? fn? (map handle [:invoke! :close! :alive?])))
      (fail! :service/interface))
    (when (or (> (alength (files/utf8 (json/write-str (schema/json-value (mapv by-name grants))))) 524288)
              (> (alength (files/utf8 (json/write-str (schema/json-value (:info handle))))) 16384))
      (fail! :service/catalog-size))
    (into {}
          (for [name grants :let [tool (get by-name name)]]
            [name {:descriptor (select-keys tool [:name :description :inputSchema :outputSchema :annotations])
                   :input (external-schema/compile! (:inputSchema tool))
                   :output (when (:outputSchema tool) (external-schema/compile! (:outputSchema tool)))}]))))

(defn- failed-start [record error]
  (assoc record :status "failed" :reason (or (:error/type (ex-data error)) :service/start)))

(defn- record-unit! [{:keys [store]} id generation record]
  (store/transaction!
   store (fn [s]
           (store/set-meta! s (str generation-prefix generation) (select-keys record [:id :generation :unit]))
           (store/set-meta! s (record-key id) record))))

(defn- attempt [f]
  (try (f) nil (catch Throwable e e)))

(defn- await-uninterruptibly! [deref!]
  (loop [interrupted? false]
    (let [[outcome value] (try [:done (deref!)]
                               (catch InterruptedException _ [:interrupted])
                               (catch Throwable e [:error e]))]
      (if (= :interrupted outcome)
        (recur true)
        (do
          (when interrupted? (.interrupt (Thread/currentThread)))
          (if (= :error outcome) (throw value) value))))))

(defn- await-cleanup! [result]
  (let [result (if (instance? CompletionStage result) (.toCompletableFuture ^CompletionStage result) result)]
    (when (instance? Future result)
      (try
        (await-uninterruptibly! #(.get ^Future result))
        (catch ExecutionException e (throw (.getCause e)))))))

(defn- stopping [state generations]
  (reduce (fn [state generation]
            (let [{:keys [id phase]} (get-in state [:generations generation])]
              (if (#{:starting :running} phase)
                (-> state
                    (update :current dissoc id)
                    (assoc-in [:generations generation :phase] :retired)
                    (assoc-in [:generations generation :record :status] "stopping"))
                state)))
          state generations))

(defn- retire! [{:keys [store lifecycle]} state generations]
  (let [retired (reduce #(assoc-in %1 [:generations %2 :stop-requested?] true)
                        (stopping state generations) generations)]
    (reset! lifecycle retired)
    (doseq [generation generations
            :let [{:keys [id phase record]} (get-in retired [:generations generation])]
            :when (and (= :retired phase) (= generation (get-in retired [:latest id])))]
      ;; The unit is already journalled. A status write failure cannot prevent cleanup.
      (attempt #(store/set-meta! store (record-key id) record)))))

(declare dispatch!)

(defn- finish! [{:keys [store mutex lifecycle handles] :as runtime} generation cleanup-error]
  (let [providers
        (locking mutex
          (let [state @lifecycle
                {:keys [id dependencies record stop-requested?]} (get-in state [:generations generation])
                {:keys [done start-error]} (get @handles generation)
                providers (vals dependencies)
                record (cond
                         cleanup-error (assoc record :status "failed" :cleanup-pending true
                                              :reason (or (:error/type (ex-data cleanup-error)) :service/close))
                         (and start-error (not stop-requested?)) (failed-start record start-error)
                         :else (assoc record :status "stopped" :stopped-at (System/currentTimeMillis)))
                write-error (attempt #(store/transaction!
                                        store (fn [s]
                                                (when (= generation (get-in state [:latest id]))
                                                  (store/set-meta! s (record-key id) record))
                                                (when-not cleanup-error
                                                  (store/execute! s "DELETE FROM meta WHERE key=?"
                                                                  [(str generation-prefix generation)])))))
                state (reduce (fn [state provider]
                                (update-in state [:generations provider :dependents] disj generation))
                              (update state :generations dissoc generation) providers)]
            (swap! handles dissoc generation)
            (reset! lifecycle state)
            (deliver done {:record record :error (or cleanup-error write-error)})
            providers))]
    (dispatch! runtime providers)))

(defn- close-generation! [{:keys [mutex lifecycle handles] :as runtime} generation]
  (let [{:keys [handle calls-drained reap-on-close?]} (get @handles generation)
        close-error (when (fn? (:close! handle)) (attempt #(await-cleanup! ((:close! handle)))))]
    (locking mutex
      ;; Revoke the owner's capabilities when its cleanup settles. Its
      ;; dependency edges remain until ordinary calls finish their receipts.
      (swap! lifecycle assoc-in [:generations generation :phase] :settling)
      (when (zero? (get-in @lifecycle [:generations generation :calls]))
        (deliver calls-drained true)))
    (let [containment-error (when reap-on-close?
                              (let [unit (get-in @lifecycle [:generations generation :record :unit])]
                                (attempt #(containment/ensure-stopped! unit (containment/launcher-environment)))))]
      (await-uninterruptibly! #(deref calls-drained))
      (finish! runtime generation (or close-error containment-error)))))

(defn- dispatch! [{:keys [mutex lifecycle] :as runtime} generations]
  (doseq [generation generations
          :when (locking mutex
                  (let [{:keys [phase opening? dependents borrowed]} (get-in @lifecycle [:generations generation])]
                    (when (and (= :retired phase) (not opening?) (empty? dependents) (zero? borrowed))
                      (swap! lifecycle assoc-in [:generations generation :phase] :closing)
                      true)))]
    (doto (Thread. ^Runnable (bound-fn [] (close-generation! runtime generation)) "cordure-service-close")
      (.setDaemon true)
      (.start))))

(defn- release-call! [{:keys [mutex lifecycle handles] :as runtime} generation field]
  (let [dispatch?
        (locking mutex
          (let [state (swap! lifecycle update-in [:generations generation field] dec)
                {:keys [phase calls borrowed]} (get-in state [:generations generation])]
            (when (and (= :settling phase) (zero? calls))
              (deliver (get-in @handles [generation :calls-drained]) true))
            (and (= :retired phase) (zero? borrowed))))]
    (when dispatch? (dispatch! runtime [generation]))))

(defn- checked-call! [instance tool arguments context]
  (driver/check-context! context)
  (let [result ((get-in instance [:handle :invoke!]) tool arguments context)]
    (when (> (alength (files/utf8 (json/write-str (schema/json-value result)))) 524288)
      (fail! :service/output-size))
    (when-not (true? (:isError result))
      (when-let [output (get-in instance [:tools tool :output])]
        (external-schema/validate! output (:structuredContent result))))
    result))

(defn- admit-call! [{:keys [lifecycle handles]} generation field]
  (let [active (get-in @lifecycle [:generations generation field])]
    (when (>= active 32) (fail! :service/capacity))
    (swap! lifecycle update-in [:generations generation field] inc)
    (get @handles generation)))

(defn- check-call! [instance tool arguments context]
  (when-not ((get-in instance [:handle :alive?])) (fail! :service/not-running))
  (external-schema/validate! (get-in instance [:tools tool :input]) arguments)
  (driver/check-context! context))

(defn- bound-call! [{:keys [mutex lifecycle] :as runtime} owner id generation tools tool arguments context]
  (when-not (contains? tools tool) (fail! :service/denied))
  (let [instance (locking mutex
                   (let [state @lifecycle
                         owning (get-in state [:generations owner])
                         provider (get-in state [:generations generation])]
                     (when-not (and (= generation (get-in owning [:dependencies id]))
                                    (#{:starting :running :retired :closing} (:phase owning))
                                    (#{:running :retired} (:phase provider)))
                       (fail! :service/dependency-retired))
                     (admit-call! runtime generation :borrowed)))
        context (select-keys context [:cancelled? :deadline-ms :clock])]
    (try
      (check-call! instance tool arguments context)
      (checked-call! instance tool arguments context)
      (finally (release-call! runtime generation :borrowed)))))

(defn- bound-capabilities [runtime owner providers dependencies]
  (into {} (map (fn [[id generation]]
                  (let [tools (set (get dependencies id))
                        call! (fn [tool arguments context]
                                (bound-call! runtime owner id generation tools tool arguments context))]
                    [id {:generation generation
                         :invoke! (fn
                                    ([tool arguments] (call! tool arguments {}))
                                    ([tool arguments context] (call! tool arguments context)))}])))
        providers))

(defn- reserve-start! [{:keys [mutex lifecycle handles] :as runtime} id dependencies]
  (locking mutex
    (let [state @lifecycle]
      (when-not (:open? state) (fail! :service/closed))
      (if-let [generation (get-in state [:current id])]
        (let [{:keys [phase record]} (get-in state [:generations generation])
              {:keys [ready handle]} (get @handles generation)]
          (if (= :running phase)
            {:running record :alive? (:alive? handle)}
            {:opening ready}))
        (let [providers (into {} (map (fn [provider]
                                        (let [generation (get-in state [:current provider])]
                                          (when-not (= :running (get-in state [:generations generation :phase]))
                                            (fail! :service/dependency-unavailable))
                                          [provider generation])))
                              (keys dependencies))
              generation (str (UUID/randomUUID))
              unit (unit-name id generation)
              record {:id id :status "starting" :generation generation :unit unit :started-at (System/currentTimeMillis)}
              node {:id id :phase :starting :opening? true :record record
                    :dependencies providers :dependents #{} :calls 0 :borrowed 0}
              entry {:ready (promise) :done (promise) :calls-drained (promise)}
              state (reduce (fn [state provider]
                              (update-in state [:generations provider :dependents] conj generation))
                            (-> state
                                (assoc-in [:current id] generation)
                                (assoc-in [:latest id] generation)
                                (assoc-in [:generations generation] node))
                            (vals providers))]
          (record-unit! runtime id generation record)
          (swap! handles assoc generation entry)
          (reset! lifecycle state)
          {:generation generation :record record :providers providers :entry entry})))))

(defn- open-generation! [{:keys [store mutex lifecycle handles] :as runtime}
                        {:keys [id type spec dependencies] :as declaration}
                        {:keys [generation record providers entry]} context]
  (let [cancelled? (or (:cancelled? context) (constantly false))
        context (assoc context :cancelled? #(or (not (#{:starting :running} (get-in @lifecycle [:generations generation :phase])))
                                                (cancelled?)))
        opening? (volatile! false)
        handle (volatile! nil)
        result
        (try
          (let [options (cond-> {:context context :unit (:unit record)}
                          (seq dependencies) (assoc :dependencies (bound-capabilities runtime generation providers dependencies)))
                _ (driver/check-context! context)
                _ (vreset! opening? true)
                opened (vreset! handle ((get-in runtime [:types type :open!]) spec options))
                tools (compile-tools! runtime id opened)
                descriptors (mapv :descriptor (vals (into (sorted-map) tools)))
                record (assoc record :status "running" :info (:info opened) :tools descriptors
                              :catalog-digest (files/digest descriptors))
                status (public-status runtime declaration record ((:alive? opened)))]
            (driver/check-context! context)
            (locking mutex
              (when-not (= :starting (get-in @lifecycle [:generations generation :phase]))
                (fail! :service/start-retired))
              (store/set-meta! store (record-key id) record)
              (swap! handles update generation assoc :handle opened :tools tools)
              (swap! lifecycle update-in [:generations generation] assoc :phase :running :opening? false :record record)
              (deliver (:ready entry) {:status status}))
            {:status status})
          (catch Throwable e
            (locking mutex
              (swap! handles update generation assoc :handle @handle :start-error e :reap-on-close? @opening?)
              (swap! lifecycle #(-> (stopping % [generation])
                                    (assoc-in [:generations generation :opening?] false))))
            {:error e}))]
    (if-let [error (:error result)]
      (do (dispatch! runtime [generation])
          (await-uninterruptibly! #(deref (:done entry)))
          (deliver (:ready entry) result)
          (throw error))
      (:status result))))

(defn start! [runtime id context]
  (let [declaration (declaration! runtime id)]
    (when-not (get-in runtime [:config :grants id]) (fail! :service/denied))
    (driver/check-context! context)
    (let [{:keys [running alive? opening] :as claim} (reserve-start! runtime id (:dependencies declaration))]
      (cond
        running (public-status runtime declaration running (alive?))
        opening (let [{:keys [status error]} @opening]
                  (driver/check-context! context)
                  (if error (throw error) status))
        :else (open-generation! runtime declaration claim context)))))

(defn- branch [state generations]
  (reachable generations #(get-in state [:generations % :dependents])))

(defn- settle-branch! [runtime generations entries]
  (dispatch! runtime generations)
  (mapv (fn [entry] (await-uninterruptibly! #(deref (:done entry)))) entries))

(defn stop! [{:keys [store mutex lifecycle handles] :as runtime} id]
  (let [declaration (declaration! runtime id)
        [generations entries stopped]
        (locking mutex
          (let [state @lifecycle
                latest (get-in state [:latest id])]
            (if (get-in state [:generations latest])
              (let [generations (cons latest (disj (branch state [latest]) latest))]
                (retire! runtime state generations)
                [generations (mapv @handles generations) nil])
              (let [record (or (store/meta-value store (record-key id)) {:id id})
                    stopped (if (:cleanup-pending record)
                              record
                              (store/set-meta! store (record-key id)
                                               (assoc record :status "stopped" :stopped-at (System/currentTimeMillis))))]
                [nil nil stopped]))))
        settled (settle-branch! runtime generations entries)]
    (when-let [error (some :error settled)] (throw error))
    (public-status runtime declaration (or stopped (:record (first settled))) false)))

(defn tools [runtime id]
  (select-keys (status runtime id) [:id :status :generation :catalog-digest :tools :granted-tools :connected]))

(defn- with-operation! [{:keys [mutex lifecycle operations-drained]} f]
  (locking mutex
    (when-not (:open? @lifecycle) (fail! :service/closed))
    (swap! lifecycle update :operations inc))
  (try
    (f)
    (finally
      (locking mutex
        (let [{:keys [open? operations]} (swap! lifecycle update :operations dec)]
          (when (and (not open?) (zero? operations)) (deliver operations-drained true)))))))

(defn invoke!
  "Validate before admission. Once admitted, reconnect/restart never resends a call."
  [{:keys [store mutex lifecycle] :as runtime} id tool arguments receipt-id owner context recovering?]
  (declaration! runtime id)
  (when-not (contains? (set (get-in runtime [:config :grants id :tools])) tool) (fail! :service/denied))
  (with-operation!
    runtime
    (fn []
      (let [input {:service id :tool tool :arguments arguments}]
        (if (or recovering? (receipts/get-receipt store receipt-id owner))
          (receipts/execute! store receipt-id owner :service/call input recovering? #(fail! :service/receipt-missing))
          (let [[generation instance] (locking mutex
                                        (let [state @lifecycle
                                              generation (get-in state [:current id])]
                                          (when-not (= :running (get-in state [:generations generation :phase]))
                                            (fail! :service/not-running))
                                          [generation (admit-call! runtime generation :calls)]))
                cancelled? (or (:cancelled? context) (constantly false))
                context (assoc context :cancelled? #(or (not= :running (get-in @lifecycle [:generations generation :phase]))
                                                        (cancelled?)))]
            (try
              (check-call! instance tool arguments context)
              (receipts/execute!
               store receipt-id owner :service/call input false
               (fn []
                 {:service id :generation generation :tool tool
                  :value (checked-call! instance tool arguments context)}))
              (finally (release-call! runtime generation :calls)))))))))

(defn manage!
  [runtime action id receipt-id owner context recovering?]
  (when-not (#{"start" "stop"} action) (fail! :service/action))
  (declaration! runtime id)
  (when-not (get-in runtime [:config :grants id]) (fail! :service/denied))
  (with-operation!
    runtime
    #(receipts/execute! (:store runtime) receipt-id owner :service/lifecycle {:action action :service id}
                        recovering? (fn [] (case action "start" (start! runtime id context) "stop" (stop! runtime id))))))

(defn close! [{:keys [mutex lifecycle handles operations-drained shutdown config] :as runtime}]
  (let [batches
        (locking mutex
          (let [state @lifecycle]
            (when (:open? state)
              (let [generations (keys (:generations state))
                    handles @handles]
                (retire! runtime (assoc state :open? false) generations)
                (when (zero? (:operations state)) (deliver operations-drained true))
                (mapv (fn [{:keys [id]}]
                        (let [roots (filter #(= id (get-in state [:generations % :id])) generations)
                              batch (branch state roots)]
                          [batch (mapv handles batch)]))
                      (:declarations config))))))]
    (when batches
      (let [errors (reduce (fn [errors [generations entries]]
                             (into errors (keep :error) (settle-branch! runtime generations entries)))
                           [] batches)]
        (await-uninterruptibly! #(deref operations-drained))
        (deliver shutdown (first errors))))
    (when-let [error (await-uninterruptibly! #(deref shutdown))] (throw error))))
