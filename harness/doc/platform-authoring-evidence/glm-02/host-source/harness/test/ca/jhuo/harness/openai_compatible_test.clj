(ns ca.jhuo.harness.openai-compatible-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.deepseek-test :as http]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.openai-compatible :as compatible]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.support :refer [error-data]]
            [clojure.test :refer [deftest is]]))

(def unlimited {:max-model-requests nil :max-candidates nil :task-timeout-ms nil :model-timeout-ms nil})

(deftest local-provider-roundtrips-native-reasoning-without-auth-or-token-cap
  (let [requests (atom [])]
    (http/with-server
      (fn [exchange]
        (let [body (schema/read-json (slurp (.getRequestBody exchange)))]
          (swap! requests conj body)
          (is (nil? (.getFirst (.getRequestHeaders exchange) "Authorization")))
          (is (nil? (.getFirst (.getRequestHeaders exchange) "Upgrade")))
          (is (not (contains? body :max_tokens)))
          (if (= "tool" (:role (last (:messages body))))
            (http/respond exchange 200 {:model "local-model" :usage {:prompt_tokens 17 :completion_tokens 2 :total_tokens 19}
                                        :choices [{:finish_reason "stop" :message {:content "ready"}}]})
            (http/respond exchange 200 {:choices [{:finish_reason "tool_calls"
                                                   :message {:content nil :reasoning "native reasoning"
                                                             :tool_calls [{:id "local-call" :type "function"
                                                                           :function {:name "echo" :arguments "{}"}}]}}]}))))
      (fn [url]
        (let [model (compatible/plugin {:model "local-model" :base-url url :allow-http? true})
              tool {:plugin/id :test/echo :program seed/empty-program :handlers {}
                    :contributions {:tool {:target :harness/tools
                                          :value {:key "echo" :value {:adapter :test/echo}}}}
                    :adapters {:test/echo (constantly "ready")}}
              bundle (runtime/prepare-harness seed/host (seed/catalog [model tool]))
              result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "echo"}
                                       {:limits unlimited})]
          (is (= [:completed "ready"] ((juxt :status :reply) result)))
          (is (= 2 (count @requests)))
          (is (= "native reasoning" (get-in (last @requests) [:messages 2 :reasoning])))
          (is (nil? (get-in result [:state :deadline-ms])))
          (is (= (:state result) (agent/replay nil (:events result))))
          (is (= {:prompt_tokens 17 :completion_tokens 2 :total_tokens 19}
                 (get-in (last (filter #(= :model/result (:event/type %)) (:events result))) [:response :provider/metadata :usage]))))))))

(deftest unlimited-http-remains-cancellable
  (let [received (promise)]
    (http/with-server
      (fn [_] (deliver received true) (try (Thread/sleep 30000) (catch InterruptedException _ nil)))
      (fn [url]
        (let [model (compatible/plugin {:model "local-model" :base-url url :allow-http? true})
              bundle (runtime/prepare-harness seed/host (seed/catalog [model]))
              result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "wait"}
                                       {:limits unlimited :cancelled? #(realized? received)})]
          (is (= [:incomplete :cancelled] ((juxt :status :reason) result)))
          (is (= 1 (get-in result [:state :model-requests]))))))))

(deftest remote-http-is-an-explicit-config-choice
  (let [options {:model "local-model" :base-url "http://192.0.2.1:8888/v1"}]
    (is (= :model/config (:error/type (error-data #(compatible/plugin options)))))
    (is (= :seed/openai-compatible (:plugin/id (compatible/plugin (assoc options :allow-http? true)))))
    (is (= :model/config (:error/type (error-data #(compatible/plugin (assoc options :allow-http? true :max-tokens 0))))))))
