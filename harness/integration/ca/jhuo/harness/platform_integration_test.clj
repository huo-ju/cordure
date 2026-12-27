(ns ca.jhuo.harness.platform-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jobs :as jobs]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.platform-fixture :as fixture]
            [ca.jhuo.harness.services :as services]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.subagents :as subagents]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files LinkOption]))

(defn- eventually [f]
  (let [end (+ (System/currentTimeMillis) 30000)]
    (loop []
      (if-let [result (f)] result
          (if (> (System/currentTimeMillis) end) (throw (ex-info "Background work did not settle" {}))
              (do (Thread/sleep 10) (recur)))))))

(defn- invoke [host tool args]
  (:result (app/invoke-tool! host "owner" tool args {:limits subagents/unbounded-budgets})))

(deftest command-jobs-are-asynchronous-owned-bounded-and-cancellable-with-durable-logs
  (let [root (temp-dir) host (fixture/open! root) runtime (get-in host [:platform :jobs])]
    (try
      (is (true? (:enabled (platform/info (:platform host)))))
      (is (empty? (:jobs (jobs/list-jobs runtime "owner"))))
      (is (= "queued" (:status (invoke host "job_manager" {:action "start" :profile "slow" :job_id "slow"}))))
      (eventually #(some (fn [line] (= "started" (:text line)))
                         (:lines (jobs/output! runtime "slow" "owner" "stdout" 1 10))))
      (let [other (fixture/open! (temp-dir)) other-jobs (get-in other [:platform :jobs])]
        (try
          (invoke other "job_manager" {:action "start" :profile "slow" :job_id "slow"})
          (eventually #(some (fn [line] (= "started" (:text line)))
                             (:lines (jobs/output! other-jobs "slow" "owner" "stdout" 1 10))))
          (jobs/cancel! other-jobs "slow" "owner")
          (is (= "cancelled" (:status (jobs/join! other-jobs "slow" "owner" 30000 {}))))
          (is (= "running" (:status (jobs/get-job runtime "slow" "owner"))))
          (finally (app/close! other))))
      (is (= "echo: parent-live" (:reply (app/run-task! host "other" "parent-live"))))
      (is (= "slow" (:job/id (invoke host "job_manager" {:action "start" :profile "slow" :job_id "slow"}))))
      (is (= "queued" (:status (invoke host "job_manager" {:action "start" :profile "marker" :job_id "queued"}))))
      (is (= :job/capacity
             (:error/type (error-data #(jobs/submit! runtime "excess" "owner" "command" "marker" {}
                                                     (fn [] (throw (Exception. "must not prepare"))) {})))))
      (is (= :job/access (:error/type (error-data #(jobs/get-job runtime "slow" "other")))))
      (is (= "cancelled" (:status (jobs/cancel! runtime "queued" "owner"))))
      (jobs/cancel! runtime "slow" "owner")
      (is (= "cancelled" (:status (jobs/join! runtime "slow" "owner" 30000 {}))))
      (eventually #(empty? @(:active runtime)))
      (is (not (Files/exists (.resolve root "workspace/queued-effect.txt") (make-array LinkOption 0))))
      (is (not-any? #(= "ended" (:text %)) (:lines (jobs/output! runtime "slow" "owner" "stdout" 1 10))))
      (invoke host "job_manager" {:action "start" :profile "fast" :job_id "fast"})
      (is (= "completed" (:status (jobs/join! runtime "fast" "owner" 30000 {}))))
      (is (= ["one"] (mapv :text (:lines (jobs/output! runtime "fast" "owner" "stdout" 1 1)))))
      (is (= ["two"] (mapv :text (:lines (jobs/output! runtime "fast" "owner" "stdout" 2 1)))))
      (is (= ["err"] (mapv :text (:lines (jobs/output! runtime "fast" "owner" "stderr" 1 1)))))
      (is (true? (:output-complete (jobs/output! runtime "fast" "owner" "stdout" 1 10))))
      (let [page (jobs/list-jobs runtime "owner" 0 1)
            rest (jobs/list-jobs runtime "owner" (:next-cursor page) 100)]
        (is (= ["slow"] (mapv :job/id (:jobs page))))
        (is (= ["queued" "fast"] (mapv :job/id (:jobs rest))))
        (is (not-any? :result (concat (:jobs page) (:jobs rest)))))
      (finally (app/close! host)))
    (let [host (fixture/open! root) runtime (get-in host [:platform :jobs])]
      (try
        (is (= ["cancelled" "cancelled" "completed"] (mapv :status (:jobs (jobs/list-jobs runtime "owner")))))
        (is (empty? @(:active runtime)))
        (is (= ["one" "two"] (mapv :text (:lines (jobs/output! runtime "fast" "owner" "stdout" 1 10)))))
        (finally (app/close! host))))))

(deftest receipt-write-failure-leaves-an-unknown-job-without-reexecution
  (let [root (temp-dir) executions (atom 0)
        config (jobs/configure! {:profiles {} :max-running 1 :max-queued 1})
        runner (fn [_ _ _] (swap! executions inc) {:status "completed" :result {:reply "done"}})]
    (with-open [s (store/open! root)]
      (let [runtime (jobs/open! s config nil runner (fn [_ _]))]
        (try
          (with-redefs [files/write-new! (fn [_ _] (throw (java.io.IOException. "Receipt disk failure")))]
            (jobs/submit! runtime "failed-receipt" "owner" "agent" "fixture" {} {} {})
            (is (= "unknown" (:status (jobs/join! runtime "failed-receipt" "owner" 30000 {}))))
            (eventually #(empty? @(:active runtime))))
          (is (= :job/settlement (:reason (jobs/get-job runtime "failed-receipt" "owner"))))
          (is (= "unknown" (:status (jobs/submit! runtime "failed-receipt" "owner" "agent" "fixture" {} {} {}))))
          (is (= 1 @executions))
          (finally (jobs/close! runtime)))))
    (with-open [s (store/open! root)]
      (let [runtime (jobs/open! s config nil runner (fn [_ _]))]
        (try
          (is (= "unknown" (:status (jobs/get-job runtime "failed-receipt" "owner"))))
          (is (= 1 @executions))
          (finally (jobs/close! runtime)))))))

(deftest a-failing-service-close-does-not-skip-other-services
  (let [closed (atom [])
        factory {:build-id "close-fixture-v1" :configure! identity
                 :open! (fn [spec _]
                          {:info {} :tools [] :alive? (constantly true) :invoke! (fn [_ _ _])
                           :close! #(do (swap! closed conj (:id spec))
                                        (when (= "first" (:id spec))
                                          (throw (ex-info "Fixture close failed" {:error/type :fixture/close}))))})}
        types {"close-fixture" factory}
        config (services/configure!
                {:declarations [{:id "first" :type "close-fixture" :spec {:id "first"}}
                                {:id "second" :type "close-fixture" :spec {:id "second"}}]
                 :grants {"first" {:tools []} "second" {:tools []}}} types)]
    (with-open [s (store/open! (temp-dir))]
      (let [runtime (services/open! s config types)]
        (services/start! runtime "first" {})
        (services/start! runtime "second" {})
        (is (= :fixture/close (:error/type (error-data #(services/close! runtime)))))
        (is (= ["first" "second"] @closed))
        (is (= "stopped" (:status (services/status runtime "second"))))))))

(deftest child-agents-use-snapshots-own-stores-and-explicit-immutable-artifacts
  (let [root (temp-dir) host (fixture/open! root) runtime (get-in host [:platform :jobs])]
    (try
      (let [started (invoke host "agent_start" {:profile "editor" :task "child-write" :job_id "child"})
            result (jobs/join! runtime "child" "owner" 30000 {})]
        (is (= "queued" (:status started)))
        (is (= "completed" (:status result)))
        (is (true? (get-in result [:result :reply-truncated])))
        (is (< (count (get-in result [:result :reply])) 40000))
        (is (= "parent input" (slurp (str (.resolve root "workspace/input.txt")))))
        (is (not (Files/exists (.resolve root "workspace/output.txt") (make-array LinkOption 0))))
        (is (= "parent private" (slurp (str (.resolve root "workspace/private.txt")))))
        (is (= ["output.txt"] (mapv :path (get-in result [:result :files]))))
        (is (= "child: parent input" (:text (jobs/artifact-content! runtime "child" "owner" "output.txt" 0 8192 1 nil))))
        (is (= ["child: parent input"] (mapv :text (:lines (jobs/artifact! runtime "child" "owner" "output.txt" 1 100 nil)))))
        (is (= :job/artifact-unavailable
               (:error/type (error-data #(jobs/artifact! runtime "child" "owner" "input.txt" 1 100 nil)))))
        (is (= :job/access
               (:error/type (error-data #(jobs/artifact! runtime "child" "other" "output.txt" 1 100 nil)))))
        (is (= 3000 (:total-lines (jobs/output! runtime "child" "owner" "reply" 1 1))))
        (is (seq (:lines (jobs/output! runtime "child" "owner" "events" 1 100))))
        (with-open [child (store/open-records! (get-in result [:result :store]))]
          (let [installation (store/active-installation child)
                events (store/events child (get-in result [:result :session/id]))
                start (first (filter #(= :turn/start (:event/type %)) events))]
            (is (nil? (get-in installation [:config :platform])))
            (is (= ["read" "write"] (get-in installation [:config :effects :allow-tools])))
            (is (= subagents/unbounded-budgets (select-keys (:limits start) subagents/budget-keys)))
            (is (= 2 (count (filter #(and (= :tool/result (:event/type %)) (get-in % [:result :error])) events))))
            (is (= :tool/unavailable (get-in (last (filter #(= :tool/result (:event/type %)) events)) [:result :error :code])))))
        (spit (str (.resolve (files/path (get-in result [:result :workspace])) "output.txt")) "later child modification")
        (is (= ["child: parent input"] (mapv :text (:lines (jobs/artifact! runtime "child" "owner" "output.txt" 1 100 nil)))))
        (let [calls (slurp (str (.resolve root "model-calls.edn")))]
          (spit (str (.resolve root "workspace/input.txt")) "parent later")
          (is (= "child" (:job/id (invoke host "agent_start" {:profile "editor" :task "child-write" :job_id "child"}))))
          (is (= calls (slurp (str (.resolve root "model-calls.edn")))))))
      (finally (app/close! host)))))

(deftest native-service-plugins-pin-their-factory-and-do-not-start-on-reopen
  (let [root (temp-dir) opened (atom 0) closed (atom 0) total (atom 0)
        factory {:build-id "counter-v1" :configure! identity
                 :open! (fn [_ _]
                          (swap! opened inc)
                          (let [alive (atom true)]
                            {:info {:name "counter"}
                             :tools [{:name "add" :inputSchema {:type "object" :properties {:n {:type "integer" :minimum 1}}
                                                                :required ["n"] :additionalProperties false}
                                      :outputSchema {:type "object" :properties {:total {:type "integer"}}
                                                     :required ["total"] :additionalProperties false}}]
                             :alive? #(deref alive)
                             :invoke! (fn [_ args _] {:content [] :structuredContent {:total (swap! total + (:n args))}})
                             :close! #(when (compare-and-set! alive true false) (swap! closed inc))}))}
        options (-> (fixture/config root)
                    (assoc :service-types {"counter" factory})
                    (assoc-in [:platform :services] {:declarations [{:id "count" :type "counter" :spec {}}]
                                                     :grants {"count" {:tools ["add"]}}}))
        host (app/open! options) receipt-id (atom nil)]
    (try
      (is (zero? @opened))
      (is (= "completed" (:status (invoke host "service_manager" {:action "start" :service "count"}))))
      (let [result (invoke host "service_call" {:service "count" :tool "add" :arguments {:n 3}})]
        (reset! receipt-id (:receipt/id result))
        (is (= 3 (get-in result [:result :value :structuredContent :total])))
        (is (:recovered (services/invoke! (get-in host [:platform :services]) "count" "add" {:n 3}
                                          @receipt-id "owner" {} true))))
      (is (= 3 @total))
      (finally (app/close! host)))
    (is (= 1 @closed))
    (let [host (app/open! options)]
      (try
        (is (= 1 @opened))
        (is (= "completed" (:status (invoke host "service_manager" {:action "receipt" :receipt_id @receipt-id}))))
        (is (= 3 @total))
        (finally (app/close! host))))
    (is (= :installation/incompatible
           (:error/type (error-data #(app/open! (assoc-in options [:service-types "counter" :build-id] "counter-v2"))))))))

(deftest configured-service-dependencies-work-through-the-session-operator-and-reopen
  (let [events (atom []) disposing (promise) release (promise)
        types
        {"lookup" {:build-id "lookup-v1" :configure! identity
                   :open! (fn [_ _]
                            (let [alive (atom true)]
                              {:info {} :tools [{:name "read" :inputSchema {:type "object"}}]
                               :alive? #(deref alive)
                               :invoke! (fn [_ _ _] {:alive @alive})
                               :close! #(do (reset! alive false) (swap! events conj :provider))}))}
         "indexer" {:build-id "indexer-v1" :configure! identity
                    :open! (fn [_ {:keys [dependencies]}]
                             (let [call! (get-in dependencies ["lookup" :invoke!])]
                               {:info {} :tools [] :alive? (constantly true) :invoke! (fn [_ _ _])
                                :close! (fn []
                                          (future
                                            (deliver disposing true)
                                            (when (= ::timeout (deref release 5000 ::timeout))
                                              (throw (ex-info "Cleanup barrier timed out" {})))
                                            (swap! events conj [:consumer (:alive (call! "read" {}))])))}))}}
        options (-> (fixture/config (temp-dir))
                    (assoc :service-types types)
                    (assoc-in [:platform :services]
                              {:declarations [{:id "lookup" :type "lookup" :spec {}}
                                              {:id "indexer" :type "indexer" :spec {}
                                               :dependencies {"lookup" ["read"]}}]
                               :grants {"lookup" {:tools ["read"]} "indexer" {:tools []}}}))
        host (app/open! options)]
    (try
      (doseq [id ["lookup" "indexer"]]
        (is (= "running" (get-in (invoke host "service_manager" {:action "start" :service id}) [:result :status]))))
      (let [stopped (future (invoke host "service_manager" {:action "stop" :service "lookup"}))]
        (is (= true (deref disposing 5000 ::timeout)))
        (is (empty? @events))
        (deliver release true)
        (is (= "stopped" (get-in (deref stopped 5000 ::timeout) [:result :status])))
        (is (= [[:consumer true] :provider] @events)))
      (finally
        (deliver release true)
        (app/close! host)))
    (let [reopened (app/open! (dissoc options :platform))]
      (try
        (let [[provider consumer] (:services (invoke reopened "service_manager" {:action "list"}))]
          (is (= ["stopped" "stopped"] (mapv :status [provider consumer])))
          (is (= {"lookup" ["read"]} (:dependencies consumer)))
          (is (= [[:consumer true] :provider] @events)))
        (finally (app/close! reopened))))))

(deftest offline-job-logs-use-the-persisted-command-output-limit
  (let [root (temp-dir)
        config (-> (fixture/config root)
                   (assoc-in [:coding :limits :command-output-bytes] 16777216)
                   (assoc-in [:platform :jobs :profiles]
                             {"large-log" {:argv ["/usr/bin/python3" "-c"
                                                  "import sys;sys.stdout.write('first\\n'+'x'*9437184+'\\n')"]}}))
        host (app/open! config) runtime (get-in host [:platform :jobs])]
    (try
      (app/invoke-tool! host "owner" "job_manager" {:action "start" :profile "large-log" :job_id "large-log"})
      (is (= "completed" (:status (jobs/join! runtime "large-log" "owner" 30000 {}))))
      (is (= ["first"] (mapv :text (:lines (jobs/output! runtime "large-log" "owner" "stdout" 1 1)))))
      (finally (app/close! host)))
    (with-open [s (store/open-records! (.resolve root "store"))]
      (let [runtime {:store s :root (.resolve root "store/background-jobs")}]
        (let [page (jobs/output-content! runtime "large-log" "owner" "stdout" 0 8192 1 nil)]
          (is (= 9437191 (:total page)))
          (is (= 8192 (count (:text page))))
          (is (= "x\n" (:text (jobs/output-content! runtime "large-log" "owner" "stdout" 9437189 8192 1 (:sha256 page))))))
        (is (= ["first"] (mapv :text (:lines (jobs/output! runtime "large-log" "owner" "stdout" 1 1)))))))))

(deftest child-replies-and-events-have-separate-limits-from-command-output
  (let [host (app/open! (assoc-in (fixture/config (temp-dir)) [:coding :limits :command-output-bytes] 1024))
        runtime (get-in host [:platform :jobs])]
    (try
      (app/invoke-tool! host "owner" "agent_start" {:profile "editor" :task "child-write" :job_id "child"})
      (is (= "completed" (:status (jobs/join! runtime "child" "owner" 30000 {}))))
      (is (= 3000 (:total-lines (jobs/output! runtime "child" "owner" "reply" 1 1))))
      (is (seq (:lines (jobs/output! runtime "child" "owner" "events" 1 100))))
      (finally (app/close! host)))))

(deftest resume-does-not-replace-an-attempt-that-is-still-settling
  (let [executions (atom 0) published (promise) release (promise)
        config (jobs/configure! {:profiles {} :max-running 1 :max-queued 1})]
    (with-open [s (store/open! (temp-dir))]
      (let [runtime (jobs/open! s config nil (fn [_ _ _] (swap! executions inc) {:status "unknown"}) (fn [_ _]))
            persist store/set-meta!]
        (try
          (with-redefs [store/set-meta! (fn [s k value]
                                         (let [result (persist s k value)]
                                           (when (and (= "same-job" (:job/id value)) (= "unknown" (:status value)))
                                             (deliver published true)
                                             (deref release 30000 nil))
                                           result))]
            (try
              (jobs/submit! runtime "same-job" "owner" "agent" "fixture" {} {} {})
              (is (= true (deref published 10000 nil)))
              (is (= :job/busy (:error/type (error-data #(jobs/resume-agent! runtime "same-job" "owner" {})))))
              (finally (deliver release true)))
            (eventually #(empty? @(:active runtime))))
          (finally (jobs/close! runtime)))
        (is (= 1 @executions))))))

