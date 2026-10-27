(ns ca.jhuo.harness.jobs-boundary-probe
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.jobs :as jobs]
            [ca.jhuo.harness.platform-fixture :as fixture]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is run-tests]]))

(defn- eventually [f]
  (let [end (+ (System/currentTimeMillis) 30000)]
    (loop []
      (if-let [value (f)] value
          (if (> (System/currentTimeMillis) end) (throw (ex-info "Job did not settle" {}))
              (do (Thread/sleep 10) (recur)))))))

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

(let [result (run-tests 'ca.jhuo.harness.jobs-boundary-probe)]
  (shutdown-agents)
  (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1)))
