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
  (:import [java.util UUID]))

(def built-in-types {"mcp" {:build-id "mcp-tools-2025-11-25-v1" :configure! mcp/configure! :open! mcp/open!}})
(defn- fail! [code] (throw (ex-info "Service operation rejected" {:error/type code})))
(defn- valid-name? [s] (and (string? s) (boolean (re-matches #"[A-Za-z][A-Za-z0-9_-]{0,63}" s))))
(defn- record-key [id] (str "platform.service/" id))

(defn configure! [options types]
  (when-not (and (map? options) (= #{:declarations :grants} (set (keys options)))
                 (vector? (:declarations options)) (<= (count (:declarations options)) 32)
                 (map? (:grants options)))
    (fail! :service/config))
  (let [declarations
        (mapv
         (fn [{:keys [id type spec] :as declaration}]
           (let [factory (get types type)]
             (when-not (and (= #{:id :type :spec} (set (keys declaration)))
                            (valid-name? id) (string? type) (map? spec)
                            (map? factory) (string? (:build-id factory)) (seq (:build-id factory))
                            (fn? (:configure! factory)) (fn? (:open! factory)))
               (fail! :service/declaration))
             {:id id :type type :spec ((:configure! factory) spec) :factory-build-id (:build-id factory)}))
         (:declarations options))
        ids (set (map :id declarations))]
    (when-not (and (= (count ids) (count declarations)) (set/subset? (set (keys (:grants options))) ids))
      (fail! :service/config))
    (doseq [[id grant] (:grants options)]
      (when-not (and (contains? ids id) (map? grant) (= #{:tools} (set (keys grant)))
                     (vector? (:tools grant)) (<= (count (:tools grant)) 256)
                     (every? #(and (string? %) (<= 1 (count %) 128)) (:tools grant))
                     (= (count (:tools grant)) (count (distinct (:tools grant)))))
        (fail! :service/grant)))
    (let [config {:declarations declarations :grants (:grants options)}]
      (schema/json-value config)
      config)))

(defn open!
  "Restore lifecycle records without starting services or repeating calls."
  [s config types]
  (doseq [{:keys [id type factory-build-id]} (:declarations config)]
    (when-not (= factory-build-id (get-in types [type :build-id])) (fail! :service/factory-identity))
    (let [previous (store/meta-value s (record-key id))]
      (when (contains? #{"starting" "running" "stopping"} (:status previous))
        (when-let [unit (:unit previous)]
          (when-not (re-matches #"cordure-service-[0-9a-f]{64}\.service" unit) (fail! :service/identity))
          (containment/ensure-stopped! unit (containment/launcher-environment)))
        (store/set-meta! s (record-key id) (assoc previous :status "interrupted" :reason "host-restarted")))))
  {:store s :config config :types types :instances (atom {}) :closed? (atom false)
   :locks (into {} (map (fn [{:keys [id]}] [id (Object.)]) (:declarations config)))})

(defn- declaration! [runtime id]
  (or (first (filter #(= id (:id %)) (get-in runtime [:config :declarations]))) (fail! :service/not-found)))

(defn status [runtime id]
  (let [declaration (declaration! runtime id)
        record (or (store/meta-value (:store runtime) (record-key id)) {:id id :status "stopped"})
        instance (get @(:instances runtime) id)]
    (merge (select-keys declaration [:id :type :factory-build-id]) record
           {:granted-tools (get-in runtime [:config :grants id :tools] [])
            :connected (boolean (and instance ((get-in instance [:handle :alive?]))))})))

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

(defn start! [runtime id context]
  (let [declaration (declaration! runtime id) mutex (get-in runtime [:locks id])]
    (when-not (get-in runtime [:config :grants id]) (fail! :service/denied))
    (locking mutex
      (when @(:closed? runtime) (fail! :service/closed))
      (driver/check-context! context)
      (if (get @(:instances runtime) id)
        (status runtime id)
        (let [generation (str (UUID/randomUUID)) cancelled? (atom false)
              unit (str "cordure-service-" (files/digest [id generation]) ".service")
              record {:id id :status "starting" :generation generation :unit unit :started-at (System/currentTimeMillis)}
              _ (store/set-meta! (:store runtime) (record-key id) record)
              handle (atom nil)]
          (try
            (reset! handle ((get-in runtime [:types (:type declaration) :open!]) (:spec declaration)
                            {:context context :unit unit}))
            (let [tools (compile-tools! runtime id @handle)
                  record (assoc record :status "running" :info (:info @handle) :tools (mapv :descriptor (vals (into (sorted-map) tools)))
                                :catalog-digest (files/digest (mapv :descriptor (vals (into (sorted-map) tools)))))]
              (driver/check-context! context)
              (swap! (:instances runtime) assoc id {:handle @handle :tools tools :cancelled? cancelled?
                                                    :generation generation :calls (atom 0)})
              (store/set-meta! (:store runtime) (record-key id) record)
              (status runtime id))
            (catch Throwable e
              (when @handle (try ((:close! @handle)) (catch Exception _ nil)))
              (containment/ensure-stopped! unit (containment/launcher-environment))
              (store/set-meta! (:store runtime) (record-key id)
                               (assoc record :status "failed" :reason (or (:error/type (ex-data e)) :service/start)))
              (throw e))))))))

(defn stop! [runtime id]
  (declaration! runtime id)
  (let [mutex (get-in runtime [:locks id])]
    (locking mutex
      (when-let [{:keys [handle cancelled? calls]} (get @(:instances runtime) id)]
        (reset! cancelled? true)
        (store/set-meta! (:store runtime) (record-key id) (assoc (status runtime id) :status "stopping"))
        (try
          ((:close! handle))
          (finally
            ;; Callers must settle their durable receipt before the store closes.
            (while (pos? @calls) (Thread/sleep 10))
            (swap! (:instances runtime) dissoc id))))
      (store/set-meta! (:store runtime) (record-key id)
                       (assoc (status runtime id) :status "stopped" :stopped-at (System/currentTimeMillis)))
      (status runtime id))))

(defn tools [runtime id]
  (select-keys (status runtime id) [:id :status :generation :catalog-digest :tools :granted-tools :connected]))

(defn invoke!
  "Validate before admission. Once admitted, reconnect/restart never resends a call."
  [runtime id tool arguments receipt-id owner context recovering?]
  (declaration! runtime id)
  (when-not (contains? (set (get-in runtime [:config :grants id :tools])) tool) (fail! :service/denied))
  (let [input {:service id :tool tool :arguments arguments} s (:store runtime)]
    (if (or recovering? (receipts/get-receipt s receipt-id owner))
      (receipts/execute! s receipt-id owner :service/call input recovering? #(fail! :service/receipt-missing))
      (let [mutex (get-in runtime [:locks id])
            instance
            (locking mutex
              (let [instance (get @(:instances runtime) id)]
                (when (or @(:closed? runtime) (nil? instance) @(:cancelled? instance)
                          (not ((get-in instance [:handle :alive?]))))
                  (fail! :service/not-running))
                (external-schema/validate! (get-in instance [:tools tool :input]) arguments)
                (driver/check-context! context)
                (when (>= @(:calls instance) 32) (fail! :service/capacity))
                (swap! (:calls instance) inc)
                instance))
            context (assoc context :cancelled? #(or @(:cancelled? instance)
                                                    ((or (:cancelled? context) (constantly false)))))]
        (try
          (receipts/execute!
           s receipt-id owner :service/call input false
           (fn []
             (driver/check-context! context)
             (let [result ((get-in instance [:handle :invoke!]) tool arguments context)]
               (when (> (alength (files/utf8 (json/write-str (schema/json-value result)))) 524288)
                 (fail! :service/output-size))
               (when-not (true? (:isError result))
                 (when-let [output (get-in instance [:tools tool :output])]
                   (external-schema/validate! output (:structuredContent result))))
               {:service id :generation (:generation instance) :tool tool :value result})))
          (finally (swap! (:calls instance) dec)))))))

(defn manage!
  [runtime action id receipt-id owner context recovering?]
  (when-not (#{"start" "stop"} action) (fail! :service/action))
  (declaration! runtime id)
  (when-not (get-in runtime [:config :grants id]) (fail! :service/denied))
  (receipts/execute! (:store runtime) receipt-id owner :service/lifecycle {:action action :service id}
                     recovering? #(case action "start" (start! runtime id context) "stop" (stop! runtime id))))

(defn close! [runtime]
  (when (compare-and-set! (:closed? runtime) false true)
    (let [errors (atom [])]
      (doseq [{:keys [id]} (get-in runtime [:config :declarations])]
        (try (stop! runtime id) (catch Exception e (swap! errors conj e))))
      (when-let [first-error (first @errors)] (throw first-error)))))
