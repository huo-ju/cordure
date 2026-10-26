(ns ca.jhuo.harness.deepseek-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.deepseek :as deepseek]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]])
  (:import [com.sun.net.httpserver HttpServer HttpHandler]
           [java.net InetSocketAddress]
           [java.util.concurrent Executors]))

(defn with-server [handler f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        executor (Executors/newCachedThreadPool)
        handle (bound-fn [exchange]
                 (try (handler exchange) (finally (.close exchange))))]
    (.setExecutor server executor)
    (.createContext server "/chat/completions"
                    (reify HttpHandler (handle [_ exchange] (handle exchange))))
    (.start server)
    (try (f (str "http://127.0.0.1:" (.getPort (.getAddress server))))
         (finally (.stop server 0) (.shutdownNow executor)))))

(defn respond [exchange status data]
  (let [bytes (.getBytes (json/write-str data) java.nio.charset.StandardCharsets/UTF_8)]
    (.sendResponseHeaders exchange status (alength bytes))
    (with-open [out (.getResponseBody exchange)] (.write out bytes))))

(deftest real-http-adapter-records-the-exact-body-and-roundtrips-tool-calls
  (let [recorded (atom []) requests (atom [])]
    (with-server
      (fn [exchange]
        (let [body (schema/read-json (String. (.readAllBytes (.getRequestBody exchange))
                                             java.nio.charset.StandardCharsets/UTF_8))]
          (swap! requests conj body)
          (is (= "Bearer test-only-token" (.getFirst (.getRequestHeaders exchange) "Authorization")))
          (is (= (schema/json-value body)
                 (schema/json-value (get-in (last @recorded) [:command :provider/request :body]))))
          (if (= "tool" (:role (last (:messages body))))
            (respond exchange 200 {:id "response-final" :model "test-model"
                                   :usage {:prompt_tokens 12 :completion_tokens 3 :total_tokens 15}
                                   :choices [{:finish_reason "stop" :message {:content "done"}}]})
            (respond exchange 200 {:choices [{:finish_reason "tool_calls"
                                              :message {:content nil :reasoning_content "reasoning"
                                                        :tool_calls [{:id "remote-call" :type "function"
                                                                      :function {:name "double" :arguments "{\"x\":3}"}}]}}]}))))
      (fn [url]
        (let [model (deepseek/plugin {:model "test-model" :base-url url :allow-http? true
                                      :thinking "enabled" :reasoning-effort "low"
                                      :credential (constantly "test-only-token")})
              tool {:plugin/id :test/tool :program seed/empty-program :handlers {}
                    :contributions {:tool {:target :harness/tools :value {:key "double"
                                                                         :value {:adapter :test/double :input-schema {:type "object"}}}}}
                    :adapters {:test/double (fn [{:keys [command]}] (* 2 (get-in command [:arguments :x])))}}
              bundle (runtime/prepare-harness seed/host (seed/catalog [model tool]))
              result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "double"}
                                       {:record! #(do (swap! recorded conj %) %)})]
          (is (= :completed (:status result)))
          (is (= 2 (count @requests)))
          (is (= "remote-call" (get-in (last @requests) [:messages 3 :tool_call_id])))
          (is (= "reasoning" (get-in (last @requests) [:messages 2 :reasoning_content])))
          (is (= {:type "enabled"} (:thinking (last @requests))))
          (is (= "low" (:reasoning_effort (last @requests))))
          (let [metadata (:provider/metadata (:response (last (filter #(= :model/result (:event/type %)) @recorded))))]
            (is (= {:prompt_tokens 12 :completion_tokens 3 :total_tokens 15} (:usage metadata)))
            (is (= "response-final" (:id metadata)))
            (is (nat-int? (:elapsed-ms metadata))))
          (is (not (.contains (pr-str @recorded) "test-only-token"))))))))

(deftest provider-status-and-truncation-fail-without-implicit-retry
  (doseq [[status response code]
          [[401 {} :model/auth]
           [429 {} :model/rate-limit]
           [200 {:choices [{:finish_reason "length" :message {:content "partial"}}]} :model/incomplete]]]
    (let [calls (atom 0)]
      (with-server
        (fn [exchange] (swap! calls inc) (respond exchange status response))
        (fn [url]
          (let [model (deepseek/plugin {:model "test-model" :base-url url :allow-http? true
                                        :credential (constantly "test")})
                bundle (runtime/prepare-harness seed/host (seed/catalog [model]))
                result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "x"})]
            (is (= :failed (:status result)))
            (is (= code (get-in result [:state :failure :code])))
            (is (= 1 @calls))))))))

(deftest provider-http-deadline-and-in-flight-cancellation
  (doseq [cancel? [false true]]
    (let [received (promise)]
      (with-server
        (fn [_]
          (deliver received true)
          (try (Thread/sleep 1000) (catch InterruptedException _ nil)))
        (fn [url]
          (let [model (deepseek/plugin {:model "test-model" :base-url url :allow-http? true
                                        :credential (constantly "test")})
                bundle (runtime/prepare-harness seed/host (seed/catalog [model]))
                result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "x"}
                                         (if cancel?
                                           {:cancelled? #(realized? received)}
                                           {:limits {:model-timeout-ms 100}}))]
            (if cancel?
              (do (is (= :incomplete (:status result))) (is (= :cancelled (:reason result))))
              (is (= :model/timeout (get-in result [:state :failure :code]))))))))))
