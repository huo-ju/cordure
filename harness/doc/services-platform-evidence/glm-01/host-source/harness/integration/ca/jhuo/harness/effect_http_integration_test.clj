(ns ca.jhuo.harness.effect-http-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.effect-fixture :as fixture]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.test :refer [deftest is]])
  (:import [com.sun.net.httpserver HttpServer HttpHandler]
           [java.net InetSocketAddress]
           [java.nio.file Files LinkOption]))

(def source
  "(ns plugin)
(defn step [{:keys [input results]}]
  (let [response (get-in results [0 :result])]
    (cond
      (empty? results) {:type \"call\" :tool \"http_request\" :arguments {:url (:url input) :method \"POST\" :body \"payload\"}}
      (:error response) {:type \"done\" :output {:status \"error\" :code (get-in response [:error :code])}}
      (= 1 (count results)) {:type \"call\" :tool \"write\" :arguments {:path (:path input) :content (:body response) :expected_version \"absent\"}}
      :else {:type \"done\" :output {:status (get-in results [1 :result :status]) :body (:body response)}})))")

(defn- manifest [url]
  {:format 1 :kind "effect-tool" :plugin-id "workflow/http" :tool-name "http_flow"
   :description "Send a granted HTTP request and save the response in the workspace." :entry "plugin/step"
   :input-schema (contracts/object-schema {:url contracts/text-schema :path contracts/text-schema} [:url :path])
   :output-schema {:type "object"} :effects ["http_request" "write"]
   :examples [{:input {:url url :path "example.txt"}
               :effects [{:tool "http_request" :arguments {:url url :method "POST" :body "payload"}
                          :result {:status "completed" :status_code 200 :body "reply" :truncated false :recovered false}}
                         {:tool "write" :arguments {:path "example.txt" :content "reply" :expected_version "absent"}
                          :result {:path "example.txt" :status "applied" :before-version "absent" :version "v1" :changes []}}]
               :output {:status "applied" :body "reply"}}]})

(defn- child [directory mode url]
  (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                        "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                        "clojure.main" "-m" "ca.jhuo.harness.effect-http-fixture" (str directory) mode url]
                 :timeout-ms 90000 :output-bytes 1048576}))

(deftest installed-http-workflow-honors-grants-and-does-not-resend-a-post-after-jvm-loss
  (let [hits (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        _ (.createContext server "/" (reify HttpHandler
                                      (handle [_ exchange]
                                        (swap! hits conj {:method (.getRequestMethod exchange) :body (slurp (.getRequestBody exchange))})
                                        (.sendResponseHeaders exchange 200 5)
                                        (with-open [output (.getResponseBody exchange)] (.write output (files/utf8 "reply"))))))
        _ (.start server)
        origin (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        url (str origin "/effect") directory (temp-dir)
        host (fixture/open! directory {:effects {:allow-tools ["http_request" "write"]
                                                  :http {:origins {origin {:methods ["POST"]}}}}})]
    (try
      (try
        (let [candidate (fixture/candidate! host "http" (manifest url) source)]
          (is (= :accept (get-in candidate [:check :decision])) (pr-str (:check candidate)))
          (is (empty? @hits))
          (is (Files/notExists (.resolve directory "workspace/example.txt") (make-array LinkOption 0)))
          (is (= :completed (:status (fixture/install! host "install" candidate)))))
        (let [result (fixture/invoke! host "http-normal" "http_flow" {:url url :path "normal"})]
          (is (= :completed (:status result)))
          (is (= {:status "applied" :body "reply"} (files/decode (:reply result))))
          (is (= "reply" (slurp (str (.resolve directory "workspace/normal")))))
          (is (= [{:method "POST" :body "payload"}] @hits)))
        (let [result (fixture/invoke! host "http-denied" "http_flow" {:url "https://not-granted.invalid/" :path "denied"})]
          (is (= {:status "error" :code "http/origin-denied"} (files/decode (:reply result))))
          (is (= 1 (count @hits)))
          (is (Files/notExists (.resolve directory "workspace/denied") (make-array LinkOption 0))))
        (finally (app/close! host)))
      (let [crashed (child directory "crash" url)]
        (is (= [:exited 67] ((juxt :status :exit) crashed)) (:stderr crashed)))
      (is (= 2 (count @hits)))
      (let [resumed (child directory "resume" url)]
        (is (= [:exited 0] ((juxt :status :exit) resumed)) (:stderr resumed))
        (is (= :effect/unknown (get-in (files/decode (:reply (files/decode (:stdout resumed)))) [:error :code]))))
      (is (= 2 (count @hits)))
      (is (Files/notExists (.resolve directory "workspace/after-crash") (make-array LinkOption 0)))
      (with-open [s (store/open! (.resolve directory "store"))]
        (let [events (store/events s "http-crash")
              results (filter #(= :effect/result (:event/type %)) events)]
          (is (= ["http_request"] (mapv :tool results)))
          (is (= {:status "unknown" :recovered true :reason "interrupted"} (:result (first results))))
          (is (= :idle (:phase (agent/replay nil events))))
          (is (empty? (store/query s "SELECT id FROM commands WHERE status!='settled'" [])))))
      (finally (.stop server 0)))))
