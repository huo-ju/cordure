(ns ca.jhuo.harness.effect-http-test
  (:require [ca.jhuo.harness.effect-http :as http]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.support :refer [error-data]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [com.sun.net.httpserver HttpServer HttpHandler]
           [java.net InetSocketAddress]
           [java.util.concurrent Executors ExecutorService]))

(defn- server [handler]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        executor (Executors/newCachedThreadPool)]
    (.setExecutor server executor)
    (.createContext server "/" (reify HttpHandler (handle [_ exchange] (handler exchange))))
    (.start server)
    {:server server :executor executor :origin (str "http://127.0.0.1:" (.getPort (.getAddress server)))}))

(defn- stop! [{:keys [^HttpServer server ^ExecutorService executor]}]
  (.stop server 0) (.shutdownNow executor))

(defn- reply! [exchange status body]
  (let [bytes (files/utf8 body)]
    (.sendResponseHeaders exchange status (alength bytes))
    (with-open [output (.getResponseBody exchange)] (.write output bytes))))

(defn- command [config url method & [extra]]
  {:tool/input (http/prepare! config (merge {:url url :method method} extra))})

(deftest http-grants-are-exact-and-credential-values-do-not-cross-the-boundary
  (let [hits (atom [])
        endpoint (server (fn [exchange]
                           (let [path (str (.getRequestURI exchange))
                                 auth (.getFirst (.getRequestHeaders exchange) "Authorization")
                                 body (slurp (.getRequestBody exchange))]
                             (swap! hits conj {:path path :method (.getRequestMethod exchange) :auth auth :body body})
                             (if (= path "/redirect")
                               (do (.add (.getResponseHeaders exchange) "Location" "/target")
                                   (reply! exchange 302 "redirect"))
                               (reply! exchange 200 (str "ok:" auth ":" body))))))
        origin (:origin endpoint)
        config (http/configure! {:origins {origin {:methods ["POST" "GET"]
                                                  :credential {:env "EFFECT_TEST_TOKEN" :header "Authorization" :prefix "Bearer "}}}})
        secret "synthetic-token-7"
        credential (fn [env] (is (= "EFFECT_TEST_TOKEN" env)) secret)]
    (try
      (let [c (command config (str origin "/data?q=1") "POST" {:body "hello" :headers {"Content-Type" "text/plain"}})
            result (http/execute! config c {} false credential)]
        (is (= "completed" (:status result)))
        (is (= 200 (:status_code result)))
        (is (= "ok:Bearer [REDACTED]:hello" (:body result)))
        (is (not (str/includes? (pr-str [config c result]) secret)))
        (is (= [{:path "/data?q=1" :method "POST" :auth (str "Bearer " secret) :body "hello"}] @hits)))
      (let [result (http/execute! config (command config (str origin "/redirect") "GET") {} false credential)]
        (is (= 302 (:status_code result)))
        (is (= ["/data?q=1" "/redirect"] (mapv :path @hits))))
      (doseq [[args code]
              [[{:url "http://localhost:1/" :method "GET"} :http/origin-denied]
               [{:url (str origin "/") :method "DELETE"} :http/method-denied]
               [{:url (str origin "/") :method "GET" :body "x"} :http/body]
               [{:url (str origin "/") :method "GET" :headers {"AUTHORIZATION" "caller"}} :http/headers]
               [{:url (str origin "/") :method "GET" :headers {"X-Test" "one" "x-test" "two"}} :http/headers]
               [{:url (str origin "/") :method "GET" :headers {"X-Test" "bad\nheader"}} :http/headers]
               [{:url (str origin "/#fragment") :method "GET"} :http/url]
               [{:url "https://user:pass@example.com/" :method "GET"} :http/url]]]
        (is (= code (:error/type (error-data #(http/prepare! config args))))))
      (is (= 2 (count @hits)))
      (let [bounded (assoc config :response-bytes 3)
            result (http/execute! bounded (command bounded (str origin "/long") "GET") {} false credential)]
        (is (= "ok:" (:body result)))
        (is (true? (:truncated result))))
      (is (= :http/credential-unavailable
             (:error/type (error-data #(http/execute! config (command config (str origin "/none") "GET") {} false (constantly nil))))))
      (is (= 3 (count @hits)))
      (let [bounded (assoc config :response-bytes 15)
            result (http/execute! bounded (command bounded (str origin "/partial-secret") "GET") {} false credential)]
        (is (= "ok:Bearer [REDACTED]" (:body result)))
        (is (true? (:truncated result))))
      (finally (stop! endpoint)))))

(deftest cancelled-post-is-unknown-and-recovery-never-sends-it-again
  (let [received (promise) release (promise) cancelled (atom false) hits (atom 0)
        endpoint (server (fn [exchange]
                           (swap! hits inc)
                           (slurp (.getRequestBody exchange))
                           (.sendResponseHeaders exchange 200 0)
                           (with-open [output (.getResponseBody exchange)]
                             (.write output (files/utf8 "start")) (.flush output)
                             (deliver received true)
                             (deref release 5000 nil))))
        config (http/configure! {:origins {(:origin endpoint) {:methods ["POST"]}}})
        c (command config (str (:origin endpoint) "/slow") "POST" {:body "publish"})
        result (future (http/execute! config c {:cancelled? #(deref cancelled)} false))]
    (try
      (is (= true (deref received 5000 ::timeout)))
      (reset! cancelled true)
      (is (= {:status "unknown" :recovered false :reason "cancelled"} (deref result 2000 ::timeout)))
      (is (= {:status "unknown" :recovered true :reason "interrupted"}
             (http/execute! config c {:cancelled? (constantly true)} true)))
      (is (= 1 @hits))
      (finally (deliver release true) (stop! endpoint) (future-cancel result)))))

(deftest response-body-timeout-is-bounded-and-distinct-from-task-deadline
  (let [received (promise) release (promise) now (atom 1000)
        endpoint (server (fn [exchange]
                           (.sendResponseHeaders exchange 200 0)
                           (with-open [output (.getResponseBody exchange)]
                             (.write output (files/utf8 "start")) (.flush output)
                             (deliver received true)
                             (deref release 5000 nil))))
        config (http/configure! {:origins {(:origin endpoint) {:methods ["GET"]}}})
        c (command config (str (:origin endpoint) "/slow") "GET")
        result (future (error-data (fn [] (http/execute! config c {:clock #(deref now)} false))))]
    (try
      (is (= true (deref received 5000 ::timeout)))
      (reset! now 40000)
      (is (= :http/timeout (:error/type (deref result 2000 {}))))
      (finally (deliver release true) (stop! endpoint) (future-cancel result)))))

(deftest http-policy-canonicalizes-origins-and-refuses-inline-secrets
  (is (= {"https://example.com" {:methods ["GET"]}}
         (:origins (http/configure! {:origins {"HTTPS://EXAMPLE.com:443/" {:methods ["GET"]}}}))))
  (doseq [config [{:origins {"https://example.com/path" {:methods ["GET"]}}}
                  {:origins {"https://example.com?token=x" {:methods ["GET"]}}}
                  {:origins {"https://example.com" {:methods ["CONNECT"]}}}
                  {:origins {"https://example.com" {:methods ["GET"] :credential {:token "secret"}}}}
                  {:origins {"https://example.com" {:methods ["GET"]}} :credential "inline"}
                  {:origins {"https://example.com" {:methods ["GET"]}} :response-bytes 0}]]
    (is (some? (:error/type (error-data #(http/configure! config)))))))
