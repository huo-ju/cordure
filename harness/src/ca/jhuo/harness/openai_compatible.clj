(ns ca.jhuo.harness.openai-compatible
  "An explicitly configured Chat Completions service, including local models."
  (:require [ca.jhuo.harness.chat-completions :as chat])
  (:import [java.net URI]))

(defn plugin [{:keys [model base-url max-tokens allow-http?] :as options}]
  (when-not (and (string? model) (seq model) (string? base-url) (seq base-url))
    (throw (ex-info "Configure an explicit model id and base URL" {:error/type :model/config})))
  (let [uri (URI/create base-url)]
    (when (or (not (.getHost uri)) (.getUserInfo uri) (.getQuery uri) (.getFragment uri)
              (not (or (= "https" (.getScheme uri)) (and allow-http? (= "http" (.getScheme uri)))))
              (and (some? max-tokens) (not (and (integer? max-tokens) (pos? max-tokens))))
              (and (contains? options :stream) (not (boolean? (:stream options)))))
      (throw (ex-info "Invalid provider configuration" {:error/type :model/config}))))
  {:plugin/id :seed/openai-compatible
   :program {:components {} :wiring {} :entries #{}}
   :handlers {:seed/openai-compatible-request chat/prepare-request}
   :contributions
   {:model {:target :harness/models
            :value {:key :openai-compatible
                    :value {:adapter :seed/openai-compatible-adapter
                            :prepare-request :seed/openai-compatible-request
                            :managed? true :remote-model model :base-url base-url :max-tokens max-tokens
                            :stream (boolean (:stream options))}}}}
   :adapters {:seed/openai-compatible-adapter (chat/adapter (assoc options :credential-required? false))}})
