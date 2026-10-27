(ns ca.jhuo.harness.mcp-integration-test
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.mcp :as mcp]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.service-receipts :as receipts]
            [ca.jhuo.harness.services :as services]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files LinkOption]
           [java.util.concurrent TimeUnit]))

(defn- fixture-path [] (str (.toAbsolutePath (files/path "integration/fixtures/mcp_server.py"))))
(defn- stdio-config [root]
  {:transport "stdio" :directory (str root) :argv ["/usr/bin/python3" (fixture-path) (str root)]})

(defn- requests [root]
  (let [path (.resolve root "requests.jsonl")]
    (if (Files/exists path (make-array LinkOption 0))
      (into [] (keep #(try (schema/read-json %) (catch Exception _ nil))) (str/split-lines (slurp (str path)))) [])))

(defn- eventually [f]
  (let [deadline (+ (System/currentTimeMillis) 15000)]
    (loop []
      (if-let [value (f)] value
          (if (> (System/currentTimeMillis) deadline) (throw (ex-info "Fixture did not become ready" {}))
              (do (Thread/sleep 10) (recur)))))))

(defn- async [f]
  (let [result (promise)]
    (doto (Thread. ^Runnable #(deliver result (f))) (.setDaemon true) (.start))
    result))

(deftest stdio-services-enforce-grants-schemas-and-durable-no-replay-receipts
  (let [root (temp-dir) directory (.resolve root "store")
        types {"fixture" {:build-id "fixture-1" :configure! mcp/configure!
                           :open! (fn [spec context] (mcp/open! spec (assoc context :credential (constantly "fixture-token"))))}}
        config (services/configure!
                {:declarations [{:id "tools" :type "fixture" :spec (assoc (stdio-config root) :env-refs {"FIXTURE_TOKEN" "TOKEN_REF"})}]
                 :grants {"tools" {:tools ["echo" "fail" "secret" "drop" "bad_output"]}}} types)]
    (with-open [s (store/open! directory)]
      (let [runtime (services/open! s config types)]
        (try
          (is (= "stopped" (:status (services/status runtime "tools"))))
          (is (empty? (requests root)))
          (is (= "running" (:status (services/start! runtime "tools" {}))))
          (is (= ["bad_output" "drop" "echo" "fail" "secret"] (mapv :name (:tools (services/tools runtime "tools")))))
          (let [result (services/invoke! runtime "tools" "echo" {:value 3} "call-1" "owner" {} false)]
            (is (= "completed" (:status result)))
            (is (= {:value 3} (get-in result [:result :value :structuredContent])))
            (is (:recovered (services/invoke! runtime "tools" "echo" {:value 3} "call-1" "owner" {} false))))
          (is (= :service/receipt-conflict
                 (:error/type (error-data #(services/invoke! runtime "tools" "echo" {:value 4} "call-1" "owner" {} false)))))
          (is (= :service/receipt-access (:error/type (error-data #(receipts/get-receipt s "call-1" "other")))))
          (is (= :service/schema-invalid
                 (:error/type (error-data #(services/invoke! runtime "tools" "echo" {:value 0} "invalid" "owner" {} false)))))
          (is (nil? (receipts/get-receipt s "invalid" "owner")))
          (is (= :service/denied
                 (:error/type (error-data #(services/invoke! runtime "tools" "unsupported" {} "denied" "owner" {} false)))))
          (is (true? (get-in (services/invoke! runtime "tools" "fail" {} "error" "owner" {} false)
                            [:result :value :isError])))
          (is (= "unknown" (:status (services/invoke! runtime "tools" "bad_output" {} "bad-output" "owner" {} false))))
          (let [result (services/invoke! runtime "tools" "secret" {} "secret" "owner" {} false)]
            (is (str/includes? (pr-str result) "[REDACTED]"))
            (is (not (str/includes? (pr-str result) "fixture-token"))))
          (is (= "unknown" (:status (services/invoke! runtime "tools" "drop" {} "effect" "owner" {} false))))
          (is (= "effect\n" (slurp (str (.resolve root "effects")))))
          (is (= 1 (count (filter #(= "echo" (:tool %)) (requests root)))))
          (finally (services/close! runtime)))))
    (with-open [s (store/open! directory)]
      (receipts/interrupt! s)
      (let [runtime (services/open! s config types) before (count (requests root))]
        (try
          (is (= "stopped" (:status (services/status runtime "tools"))))
          (is (= before (count (requests root))))
          (services/start! runtime "tools" {})
          (is (= "unknown" (:status (services/invoke! runtime "tools" "drop" {} "effect" "owner" {} true))))
          (is (= "effect\n" (slurp (str (.resolve root "effects")))))
          (is (= 1 (count (filter #(= "drop" (:tool %)) (requests root)))))
          (finally (services/close! runtime)))))))

(deftest stdio-cancellation-and-catalog-change-do-not-replay-requests
  (let [root (temp-dir) config (mcp/configure! (stdio-config root)) client (mcp/open! config {})
        cancelled? (atom false)]
    (try
      (let [result (async #(error-data (fn [] ((:invoke! client) "sleep" {} {:cancelled? (fn [] @cancelled?)}))))]
        (eventually #(some (fn [r] (= "sleep" (:tool r))) (requests root)))
        (reset! cancelled? true)
        (is (= :task/cancelled (:error/type (deref result 5000 ::timeout))))
        (is (eventually #(some (fn [r] (= "notifications/cancelled" (:method r))) (requests root)))))
      ((:invoke! client) "change" {} {})
      (is (= :mcp/catalog-changed (:error/type (error-data #((:invoke! client) "echo" {:value 1} {})))))
      (is (empty? (filter #(= "echo" (:tool %)) (requests root))))
      (finally ((:close! client))))))

(deftest streamable-http-json-and-sse-preserve-session-version-credentials-and-cancellation
  (let [root (temp-dir)
        server (.start (ProcessBuilder. ^java.util.List ["/usr/bin/python3" (fixture-path) (str root) "--http"]))]
    (try
      (eventually #(Files/exists (.resolve root "port") (make-array LinkOption 0)))
      (let [port (str/trim (slurp (str (.resolve root "port"))))]
        (doseq [path ["/json" "/sse"]]
          (let [events (atom [])
                config (mcp/configure! {:transport "http" :url (str "http://127.0.0.1:" port path)
                                        :allow-http? true :credential {:env "TOKEN_REF" :prefix "Bearer "}})
                client (mcp/open! config {:credential (constantly "fixture-token") :notify! #(swap! events conj %)})]
            (try
              (is (= 8 (count (:tools client))))
              (is (= {:value "abc"} (:structuredContent ((:invoke! client) "echo" {:value "abc"} {}))))
              (is (= "echo λ" (get-in ((:invoke! client) "echo" {:value 7} {}) [:content 0 :text])))
              (when (= "/sse" path) (is (seq @events)))
              (let [before (count (filter #(= "sleep" (:tool %)) (requests root))) signal (atom false)
                    result (async #(error-data (fn [] ((:invoke! client) "sleep" {} {:cancelled? (fn [] @signal)}))))]
                (eventually #(> (count (filter (fn [r] (= "sleep" (:tool r))) (requests root))) before))
                (reset! signal true)
                (is (= :task/cancelled (:error/type (deref result 5000 ::timeout)))))
              (finally ((:close! client)))))))
      (let [http (filter :http (requests root))]
        (is (every? :authorized http))
        (is (= 2 (count (filter #(nil? (:version %)) http))))
        (is (every? #(= "fixture-session" (:session %)) (filter :version http))))
      (finally
        (.destroyForcibly server)
        (.waitFor server 3 TimeUnit/SECONDS)))))
