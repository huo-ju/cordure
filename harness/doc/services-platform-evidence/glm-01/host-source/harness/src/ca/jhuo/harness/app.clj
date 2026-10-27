(ns ca.jhuo.harness.app
  "The small host: open a store, compose seed plugins, serialize each session."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.context :as context]
            [ca.jhuo.harness.deepseek :as deepseek]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.events :as events]
            [ca.jhuo.harness.effects :as effects]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.openai-compatible :as compatible]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.services :as services]
            [ca.jhuo.harness.sessions :as sessions]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.worker :as worker]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files FileVisitOption LinkOption]
           [java.util UUID]
           [java.util.function Function]))

(declare open! close! run-task! resume!)

(defn- code-fingerprint [anchor relative-directory]
  ;; A directory resource can resolve to test/ or dev/ before src/ on the
  ;; classpath. Anchor the root to a unique production source file instead.
  (let [url (io/resource anchor)]
    (when-not (and url (= "file" (.getProtocol url)))
      (throw (ex-info "P2 currently runs from the source distribution"
                      {:error/type :host/distribution :resource anchor})))
    (let [root (files/path (.resolve (.toURI url) relative-directory))]
      (with-open [paths (Files/walk root (make-array FileVisitOption 0))]
        (->> (.toList paths)
             (filter #(and (Files/isRegularFile % (make-array LinkOption 0))
                            (str/ends-with? (str %) ".clj")))
             (sort-by str)
             (mapv #(vector (str (.relativize root %)) (files/sha256-file %))))))))

(defn host-build-id [model-build-id]
  (str "host-" (files/digest
                 {:harness (code-fingerprint "ca/jhuo/harness/app.clj" ".")
                  :kernel (code-fingerprint "ca/jhuo/cordure.clj" "cordure/")
                  :facade (files/sha256 (slurp (io/resource "ca/jhuo/cordure.clj")))
                  :dependencies
                  (mapv (fn [[anchor relative]]
                          (files/sha256-file (files/path (.resolve (.toURI (io/resource anchor)) relative))))
                        [["ca/jhuo/harness/app.clj" "../../../../deps.edn"]
                         ["ca/jhuo/cordure.clj" "../../../deps.edn"]])
                  :model-build-id model-build-id})))

(defn open!
  "Credentials are looked up by reference at request time. Reopening without
  new configuration uses the persisted workspace/provider configuration."
  [{:keys [directory workspace allowed-paths provider model-plugin model-build-id fault coding context effects
           platform instructions service-types]}]
  (let [s (store/open! directory)]
    (try
      (let [saved (:config (store/active-installation s))
            _ (when (some #(contains? services/built-in-types %) (keys service-types))
                (throw (ex-info "Built-in service types cannot be replaced" {:error/type :service/factory-identity})))
            service-types (merge services/built-in-types service-types)
            provider (or provider (:provider saved))
            _ (when (some #(not (#{:kind :model :base-url :max-tokens :api-key-env :thinking :reasoning-effort :allow-http? :stream} %)) (keys provider))
                (throw (ex-info "Provider configuration accepts credential references only"
                                {:error/type :host/provider-config})))
            _ (when-not (or model-plugin provider)
                (throw (ex-info "A model provider must be configured" {:error/type :host/model})))
            _ (when (and (not model-plugin) (not (#{"deepseek" "openai-compatible"} (:kind provider))))
                (throw (ex-info "Unsupported provider kind" {:error/type :host/provider-kind})))
            _ (when (and model-plugin (not (string? model-build-id)))
                (throw (ex-info "Injected model plugins need a build identity" {:error/type :host/model-identity})))
            config {:workspace (str (.toRealPath (files/path (or workspace (:workspace saved) "."))
                                                 (make-array LinkOption 0)))
                    :allowed-paths (vec (sort (or allowed-paths (:allowed-paths saved) [])))
                    :provider provider :model-build-id (or model-build-id (:model-build-id saved) (str (:kind provider) "-v1"))}
            config (cond-> config
                     (or effects (:effects saved))
                     (assoc :effects (effects/configure! (or effects (:effects saved))))
                     (or context (:context saved))
                     (assoc :context (context/configure! (or context (:context saved))))
                     (or coding (:coding saved))
                     (assoc :coding (if coding
                                      (coding/configure! (:workspace config) coding
                                                         (when (= (:workspace config) (:workspace saved)) (:coding saved)))
                                      (:coding saved))))
            instructions (or instructions (:instructions saved))
            _ (when (and instructions (not (and (string? instructions) (<= (count instructions) 16384))))
                (throw (ex-info "Host instructions must be bounded text" {:error/type :host/instructions})))
            config (cond-> config instructions (assoc :instructions instructions))
            config (cond-> config
                     (or platform (:platform saved))
                     (assoc :platform (if platform (platform/configure! platform config service-types) (:platform saved))))
            runtime (worker/probe! (worker/runtime! (.resolve (:root s) "runtimes")))
            model-plugin (or model-plugin
                             (let [deepseek? (= "deepseek" (:kind provider))
                                   api-key-env (get provider :api-key-env (when deepseek? "DEEPSEEK_API_KEY"))]
                               ((if deepseek? deepseek/plugin compatible/plugin)
                                (assoc provider :credential #(when api-key-env (System/getenv api-key-env))))))
            manager (manager/create! {:store s :worker runtime :config config
                                      :host-build-id (host-build-id (:model-build-id config))
                                      :model-plugin model-plugin :fault fault :service-types service-types
                                      :child-api {:open! #(open! (assoc % :model-plugin model-plugin :model-build-id (:model-build-id config)))
                                                  :run! run-task! :resume! resume! :close! close!}})]
        ;; Reopening records interruption but never dispatches a request.
        (doseq [{:keys [session_id]} (store/query s "SELECT DISTINCT session_id FROM commands WHERE status='running'" [])]
          (store/interrupt-commands! s session_id))
        manager)
      (catch Throwable e (.close s) (throw e)))))

(defn close! [manager]
  (try (platform/close! (:platform manager))
       (finally (.close ^java.io.Closeable (:store manager)))))

(defn session-state [manager session-id]
  (agent/replay nil (store/events (:store manager) session-id)))

(defn- session-lock [manager session-id]
  (sessions/valid-id! session-id)
  (.computeIfAbsent ^java.util.concurrent.ConcurrentHashMap (:session-locks manager) session-id
                     (reify Function (apply [_ _] (Object.)))))

(defn- cancellation [manager session-id]
  (.computeIfAbsent ^java.util.concurrent.ConcurrentHashMap (:cancellations manager) session-id
                     (reify Function (apply [_ _] (atom false)))))

(defn enqueue!
  "Persist an input without waiting for the session's execution lock."
  ([manager session-id content] (enqueue! manager session-id content {}))
  ([manager session-id content options]
   (sessions/enqueue! (:store manager) session-id content options)))

(defn pending-inputs [manager session-id]
  (:inbox (session-state manager (sessions/valid-id! session-id))))

(defn cancel!
  "Pause queued work and cancel the active request cooperatively."
  [manager session-id]
  (store/transaction!
   (:store manager)
   (fn [s]
     (let [result (sessions/cancel! s session-id)]
       (reset! (cancellation manager session-id) true)
       result))))

(defn- unpause! [manager session-id]
  (store/transaction!
   (:store manager)
   (fn [s]
     (sessions/pause! s session-id false)
     (reset! (cancellation manager session-id) false))))

(defn fork!
  "Branch history at a closed turn. Workspace and installation remain shared."
  ([manager source-id target-id] (fork! manager source-id target-id nil))
  ([manager source-id target-id through]
   (sessions/fork! (:store manager) source-id target-id through)))

(defn- options [manager session-id extra]
  (merge extra
         {:session-id session-id
          :cancelled? (let [signal (cancellation manager session-id)
                            external (or (:cancelled? extra) (constantly false))]
                        #(or @signal (external)))
          :record! #(store/record-event! (:store manager) session-id %)
          :events-since! (fn [seq-no] (filterv #(> (:event/seq %) seq-no)
                                              (store/events (:store manager) session-id)))
          :with-transaction! (fn [f] (store/transaction! (:store manager) (fn [_] (f))))}))

(defn- finish-task! [manager session-id result extra]
  (loop [result result turns [result]]
    (manager/complete-continuation! manager session-id (:state result))
    (let [state (session-state manager session-id)
          bundle (manager/claim-continuation! manager session-id state)
          current (session-state manager session-id)]
      (doseq [fact (filter #(> (:event/seq %) (get-in result [:state :event/seq]))
                           (store/events (:store manager) session-id))]
        (events/notify! (:on-event extra) (assoc fact :durable? true :session/id session-id)))
      (if bundle
        (let [next (driver/continue-turn! bundle current
                                          (options manager session-id extra))]
          (recur next (conj turns next)))
        (assoc result :state current
               :turns (mapv #(select-keys % [:status :reason :reply :activation]) turns))))))

(defn- execute-input! [manager session-id state input extra]
  (let [bundle (manager/capture! manager)
        result (driver/run-turn! bundle state input
                                 (options manager session-id (assoc extra :task-id (str (UUID/randomUUID)))))]
    (finish-task! manager session-id result extra)))

(defn- drain-queued! [manager session-id result extra start-idle?]
  (loop [result result turns (:turns result) claimed [] start-idle? start-idle?]
    (let [state (session-state manager session-id)
          input (when (and (= :idle (:phase state)) (not (:paused? state))
                           (or start-idle? (= :completed (:status result))))
                  (first (:inbox state)))]
      (if input
        (let [next (execute-input! manager session-id state
                                   {:event/type :input/claimed :input/id (:input/id input) :delivery :task}
                                   (merge extra (:options input) {:mode :agent}))]
          (recur next (into (vec turns) (:turns next)) (conj claimed (:input/id input)) false))
        (cond-> (assoc result :state state :turns turns)
          (seq claimed) (assoc :completed-inputs claimed))))))

(defn- run-input! [manager session-id input extra]
  (let [lock (session-lock manager session-id)]
   (locking lock
    (let [state (session-state manager session-id)]
      (when (or (not= :idle (:phase state))
                (some #(not= :completed (:status %)) (store/continuations (:store manager) session-id)))
        (throw (ex-info "Resume the unfinished task before starting another" {:error/type :session/busy})))
      (unpause! manager session-id)
      (let [result (execute-input! manager session-id (session-state manager session-id) input extra)]
        (if (= :operator (:mode extra)) result
            (drain-queued! manager session-id result extra false)))))))

(defn run-task!
  ([manager session-id content] (run-task! manager session-id content {}))
  ([manager session-id content extra]
   (run-input! manager session-id {:event/type :user/message :content content} (assoc extra :mode :agent))))

(defn invoke-tool!
  "Execute an explicit operator tool through the same durable command protocol."
  ([manager session-id tool arguments] (invoke-tool! manager session-id tool arguments {}))
  ([manager session-id tool arguments extra]
   (when-not (and (string? tool) (<= 1 (count tool) 128) (map? arguments))
     (throw (ex-info "Invalid operator tool invocation" {:error/type :operator/arguments})))
   (let [result (run-input! manager session-id
                             {:event/type :operator/invoke
                              :call {:tool tool :call/id (str (UUID/randomUUID)) :arguments arguments}}
                             (assoc extra :mode :operator))]
     (assoc result :result (get-in result [:state :operator-result])))))

(defn operate!
  "Execute an operator package action without a model response. A publication
  still finishes and claims its unique continuation."
  ([manager session-id arguments] (operate! manager session-id arguments {}))
  ([manager session-id arguments extra]
   (invoke-tool! manager session-id "plugin_manager" arguments extra)))

(defn- resume-session! [manager session-id extra explicit?]
  (let [lock (session-lock manager session-id)]
   (locking lock
    (when explicit? (unpause! manager session-id))
    (let [before (session-state manager session-id)]
      (if (:paused? before)
        {:state before :status :paused :reply (:last-reply before)}
        (do
          (store/interrupt-commands! (:store manager) session-id)
          (let [state (session-state manager session-id)
                idle? (= :idle (:phase state))
                result (if idle?
                         {:state state :reply (:last-reply state) :status (:last-status state) :reason (:last-reason state)}
                         (driver/continue-turn! (manager/bundle-for manager (:revision state)) state
                                                (options manager session-id extra)))
                result (finish-task! manager session-id result extra)]
            (drain-queued! manager session-id result extra
                           (and idle? (= (:turn/id state) (get-in result [:state :turn/id]))
                                (or explicit? (nil? (:last-status state))))))))))))

(defn resume!
  "Explicitly resume interrupted or paused work, then drain queued tasks."
  ([manager session-id] (resume! manager session-id {}))
  ([manager session-id extra] (resume-session! manager session-id extra true)))

(defn pump!
  "Run eligible queued work. Unlike resume!, respect a durable pause."
  ([manager session-id] (pump! manager session-id {}))
  ([manager session-id extra] (resume-session! manager session-id extra false)))
