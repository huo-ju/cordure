(ns ca.jhuo.harness.streaming-test
  (:refer-clojure :exclude [chunk])
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.chat-completions :as chat]
            [ca.jhuo.harness.cli :as cli]
            [ca.jhuo.harness.deepseek-test :as http]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.openai-compatible :as compatible]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.streaming :as streaming]
            [ca.jhuo.harness.support :refer [error-data]]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io ByteArrayInputStream StringWriter]))

(defn chunk [delta finish]
  {:id "stream-id" :model "test-model" :choices [{:index 0 :delta delta :finish_reason finish}]})
(defn frame [value] (str "data: " (json/write-str value) "\n\n"))
(defn- decode [text & [limits]]
  (chat/decode-response
   (json/write-str
    (streaming/read-response! (ByteArrayInputStream. (files/utf8 text))
                              (or limits {:wire-bytes 65536 :output-bytes 4096}) 8 nil))))

(deftest sse-assembles-interleaved-tool-arguments-reasoning-and-usage
  (let [one (chunk {:role "assistant" :content "" :reasoning "think"
                    :tool_calls [{:index 0 :id "a" :type "function" :function {:name "ec" :arguments "{\"x\":"}}
                                 {:index 1 :id "b" :type "function" :function {:name "echo" :arguments "{\"x\":"}}]} nil)
        two (chunk {:reasoning " done" :tool_calls [{:index 1 :function {:arguments "2}"}}
                                                   {:index 0 :function {:name "ho" :arguments "\"汉字\"}"}}]} nil)
        text (str ": keepalive\r\n\r\n" (frame one) (frame two)
                  (frame (chunk {} "tool_calls"))
                  (frame {:choices [] :usage {:prompt_tokens 12 :completion_tokens 9 :total_tokens 21}})
                  "data: [DONE]\n\n")
        value (decode text)]
    (is (= [{:tool "echo" :call/id "a" :arguments {:x "汉字"}}
            {:tool "echo" :call/id "b" :arguments {:x 2}}] (:calls value)))
    (is (= "think done" (:reasoning value)))
    (is (= 21 (get-in value [:provider/metadata :usage :total_tokens])))))

(deftest sse-multiline-data-crlf-and-empty-final-content
  (let [text (str "\uFEFFdata: {\"choices\":\r\ndata: [{\"index\":0,\"delta\":{\"content\":\"Hello 汉字\"},\"finish_reason\":null}]}\r\n\r\n"
                  (frame (chunk {} "stop")) "data: [DONE]\r\n\r\n")]
    (is (= "Hello 汉字" (:content (decode text)))))
  (is (= "" (:content (decode (str (frame (chunk {:content ""} "stop")) "data: [DONE]\n\n"))))))

(deftest utf8-codepoints-may-cross-every-input-read-boundary
  (let [text (str (frame (chunk {:content "汉字🙂"} "stop")) "data: [DONE]\n\n")
        input (proxy [ByteArrayInputStream] [(files/utf8 text)]
                (read [buffer offset length] (proxy-super read buffer offset (min 1 length))))
        value (streaming/read-response! input {:wire-bytes 65536 :output-bytes 4096} 8 nil)]
    (is (= "汉字🙂" (get-in value [:choices 0 :message :content])))))

(deftest incomplete-corrupt-and-oversized-streams-cannot-complete
  (doseq [[label text limits code]
          [["missing terminator" (frame (chunk {:content "partial"} "stop")) nil :model/incomplete]
           ["missing finish" (str (frame (chunk {:content "partial"} nil)) "data: [DONE]\n\n") nil :model/incomplete]
           ["length" (str (frame (chunk {:content "partial"} "length")) "data: [DONE]\n\n") nil :model/incomplete]
           ["bad JSON" "data: {bad}\n\n" nil :model/invalid-response]
           ["invalid index" (str (frame (chunk {:tool_calls [{:index -1}]} nil)) "data: [DONE]\n\n") nil :model/invalid-response]
           ["raw bytes" (frame (chunk {:content "abc"} "stop")) {:wire-bytes 8 :output-bytes 4096} :model/output-limit]
           ["decoded bytes" (frame (chunk {:content "汉字"} "stop")) {:wire-bytes 65536 :output-bytes 5} :model/output-limit]]]
    (testing label (is (= code (:error/type (error-data #(decode text limits))))))))

(defn- send-frame! [out value]
  (.write out (files/utf8 (if (string? value) value (frame value))))
  (.flush out))

(deftest real-http-streaming-notifies-before-completion-and-executes-only-complete-calls
  (let [observed (promise) called (atom 0) notifications (atom []) requests (atom [])]
    (http/with-server
      (fn [exchange]
        (let [request (schema/read-json (slurp (.getRequestBody exchange)))]
          (swap! requests conj request)
          (is (true? (:stream request)))
          (is (true? (get-in request [:stream_options :include_usage])))
          (.add (.getResponseHeaders exchange) "Content-Type" "text/event-stream")
          (.sendResponseHeaders exchange 200 0)
          (with-open [out (.getResponseBody exchange)]
            (if (= "tool" (:role (last (:messages request))))
              (do (send-frame! out (chunk {:content "done"} "stop"))
                  (send-frame! out {:choices [] :usage {:total_tokens 19}}))
              (do
                (send-frame! out (chunk {:content "working 汉字"} nil))
                (is (= true (deref observed 3000 ::timeout)) "text is visible while the HTTP response is still open")
                (send-frame! out (chunk {:tool_calls [{:index 0 :id "call-a" :type "function"
                                                     :function {:name "echo" :arguments "{\"x\":"}}]} nil))
                (is (zero? @called) "partial arguments never execute")
                (send-frame! out (chunk {:tool_calls [{:index 0 :function {:arguments "3}"}}]} "tool_calls"))))
            (send-frame! out "data: [DONE]\n\n"))))
      (fn [url]
        (let [model (compatible/plugin {:model "test-model" :base-url url :allow-http? true :stream true})
              tool {:plugin/id :test/echo :program seed/empty-program :handlers {}
                    :contributions {:tool {:target :harness/tools :value {:key "echo" :value {:adapter :test/echo}}}}
                    :adapters {:test/echo (fn [{:keys [command]}] (swap! called inc) (get-in command [:arguments :x]))}}
              bundle (runtime/prepare-harness seed/host (seed/catalog [model tool]))
              result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "do it"}
                                       {:on-event (fn [event]
                                                    (swap! notifications conj event)
                                                    (when (= "working 汉字" (get-in event [:delta :content]))
                                                      (deliver observed true))
                                                    (throw (Exception. "observer failure")))})]
          (is (= [:completed "done"] ((juxt :status :reply) result)))
          (is (= 1 @called))
          (is (= 2 (count @requests)))
          (is (= 19 (get-in (last (filter #(= :model/result (:event/type %)) (:events result)))
                            [:response :provider/metadata :usage :total_tokens])))
          (is (every? #(and (string? (:request/id %)) (false? (:durable? %)))
                      (filter #(= :model/delta (:event/type %)) @notifications)))
          (is (= (:state result) (agent/replay nil (:events result)))))))))

(deftest cancelled-stream-retains-no-success-or-tool-dispatch
  (let [received (promise) calls (atom 0)]
    (http/with-server
      (fn [exchange]
        (swap! calls inc)
        (.sendResponseHeaders exchange 200 0)
        (with-open [out (.getResponseBody exchange)]
          (send-frame! out (chunk {:content "partial"} nil))
          (try (Thread/sleep 30000) (catch InterruptedException _ nil))))
      (fn [url]
        (let [model (compatible/plugin {:model "test-model" :base-url url :allow-http? true :stream true})
              bundle (runtime/prepare-harness seed/host (seed/catalog [model]))
              result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "wait"}
                                       {:limits {:model-timeout-ms nil :task-timeout-ms nil}
                                        :on-event #(when (= :model/delta (:event/type %)) (deliver received true))
                                        :cancelled? #(realized? received)})]
          (is (= [:incomplete :cancelled] ((juxt :status :reason) result)))
          (is (= 1 @calls))
          (is (empty? (filter #(= :model/result (:event/type %)) (:events result)))))))))

(deftest cli-renders-content-progress-and-summary-notices-without-changing-final-output
  (let [writer (StringWriter.) observer (cli/observer :text writer)]
    (observer {:event/type :model/delta :delta {:content "visible"}})
    (observer {:event/type :model/delta :purpose :context/summary :delta {:content "internal summary"}})
    (observer {:event/type :tool/requested :command {:tool "read"}})
    (observer {:event/type :model/requested :command {:purpose :context/summary}})
    (is (str/includes? (str writer) "visible"))
    (is (str/includes? (str writer) "[tool read]"))
    (is (str/includes? (str writer) "summarizing"))
    (is (not (str/includes? (str writer) "internal summary")))))

(deftest truncated-tool-stream-never-dispatches-even-with-a-finish-reason
  (let [called (atom 0)]
    (http/with-server
      (fn [exchange]
        (.sendResponseHeaders exchange 200 0)
        (with-open [out (.getResponseBody exchange)]
          (send-frame! out (chunk {:tool_calls [{:index 0 :id "incomplete-call" :type "function"
                                               :function {:name "echo" :arguments "{}"}}]} "tool_calls"))))
      (fn [url]
        (let [model (compatible/plugin {:model "test-model" :base-url url :allow-http? true :stream true})
              tool {:plugin/id :test/echo :program seed/empty-program :handlers {}
                    :contributions {:tool {:target :harness/tools :value {:key "echo" :value {:adapter :test/echo}}}}
                    :adapters {:test/echo (fn [_] (swap! called inc))}}
              bundle (runtime/prepare-harness seed/host (seed/catalog [model tool]))
              result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content "try"})]
          (is (= :failed (:status result)))
          (is (= :model/incomplete (get-in result [:state :failure :code])))
          (is (zero? @called)))))))
