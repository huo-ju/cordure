(ns ca.jhuo.harness.deepseek
  "DeepSeek configuration over the shared Chat Completions transport."
  (:require [ca.jhuo.harness.chat-completions :as chat])
  (:import [java.net URI]))

(def prepare-request chat/prepare-request)
(def decode-response chat/decode-response)

(defn adapter [options]
  (chat/adapter (merge {:credential #(System/getenv "DEEPSEEK_API_KEY")} options
                       {:credential-required? true :http-hosts #{"localhost" "127.0.0.1" "[::1]"}})))

(defn plugin [{:keys [model base-url max-tokens thinking reasoning-effort] :as options
               :or {base-url "https://api.deepseek.com" max-tokens 8192}}]
  (when-not (and (string? model) (seq model))
    (throw (ex-info "Configure an explicit DeepSeek model id" {:error/type :model/config})))
  (let [uri (URI/create base-url)]
    (when (or (.getUserInfo uri) (.getQuery uri) (.getFragment uri)
              (not (and (integer? max-tokens) (pos? max-tokens)))
              (and thinking (not (#{"enabled" "disabled"} thinking)))
              (and (contains? options :stream) (not (boolean? (:stream options))))
              (and reasoning-effort (not (#{"none" "low" "high" "max"} reasoning-effort)))
              (and (= "disabled" thinking) (some? reasoning-effort) (not= "none" reasoning-effort)))
      (throw (ex-info "Invalid provider configuration" {:error/type :model/config}))))
  {:plugin/id :seed/deepseek
   :program {:components {} :wiring {} :entries #{}}
   :handlers {:seed/deepseek-request prepare-request}
   :contributions
   {:model {:target :harness/models
            :value {:key :deepseek
                    :value {:adapter :seed/deepseek-adapter :prepare-request :seed/deepseek-request
                            :managed? true :remote-model model :base-url base-url :max-tokens max-tokens
                            :thinking thinking :reasoning-effort reasoning-effort :stream (boolean (:stream options))}}}}
   :adapters {:seed/deepseek-adapter (adapter options)}})
