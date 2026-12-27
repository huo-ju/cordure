(ns ca.jhuo.harness.bootstrap
  "Build identity, persisted configuration and host resource acquisition."
  (:require [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.context :as context]
            [ca.jhuo.harness.deepseek :as deepseek]
            [ca.jhuo.harness.effects :as effects]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.openai-compatible :as compatible]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.services :as services]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.worker :as worker]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files FileVisitOption LinkOption]))

(defn- code-fingerprint [anchor relative-directory]
  ;; A directory resource can resolve to test/ or dev/ before src/ on the
  ;; classpath. Anchor the root to a unique production source file instead.
  (let [url (io/resource anchor)]
    (when-not (and url (= "file" (.getProtocol url)))
      (throw (ex-info "The host currently runs from the source distribution"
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
           platform instructions service-types host-plugins]
    :or {host-plugins []}} session-api]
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
                                      :model-plugin model-plugin :host-plugins host-plugins
                                      :fault fault :service-types service-types
                                      :child-api (assoc session-api :open!
                                                        #(open! (assoc % :model-plugin model-plugin
                                                                        :model-build-id (:model-build-id config))
                                                                session-api))})]
        ;; Reopening records interruption but never dispatches a request.
        (doseq [{:keys [session_id]} (store/query s "SELECT DISTINCT session_id FROM commands WHERE status='running'" [])]
          (store/interrupt-commands! s session_id))
        manager)
      (catch Throwable e (.close s) (throw e)))))

