(ns ca.jhuo.harness.management-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.deepseek-test :as http]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.p2-demo :as demo]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data manifest]]
            [ca.jhuo.harness.worker :as worker]
            [clojure.test :refer [deftest is]])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- fresh-jvm [directory & arguments]
  (let [result (process/run!
                {:argv (into [(str (System/getProperty "java.home") "/bin/java")
                              "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                              "clojure.main" "-m" "ca.jhuo.harness.p2-demo" (str directory)] arguments)
                 :timeout-ms 120000 :output-bytes 1048576})]
    (is (= [:exited 0] ((juxt :status :exit) result)) (:stderr result))
    (files/decode (:stdout result))))

(defn- pending-call!
  "Create a genuine turn/request/result prefix, stopping at its tool request."
  [host session-id content arguments required]
  (let [bundle (manager/capture! host)
        record! #(store/record-event! (:store host) session-id %)
        state #(app/session-state host session-id)
        next-command #(driver/prepare-command bundle (agent/decide (runtime/runtime-view bundle) (state)))]
    (store/transaction!
     (:store host)
     (fn [_]
       (record! {:event/id (str session-id "/start") :event/type :turn/start
                 :session/id session-id :task/id (str session-id "/task") :turn/id session-id
                 :bundle-id (:bundle-id bundle) :revision (:revision bundle) :model :scripted
                 :limits contracts/limits :required-capabilities required
                 :deadline-ms (+ (System/currentTimeMillis) 600000)})
       (record! {:event/id (str session-id "/input") :event/type :user/message :content content})))
    (let [request (next-command)]
      (record! (protocol/requested-event request))
      (record! (protocol/result-event request
                                      {:type :tool-calls
                                       :calls [{:tool "plugin_manager" :call/id (str session-id "/call")
                                                :arguments arguments}]})))
    (let [command (next-command)]
      (record! (protocol/requested-event command))
      {:command command :context {:state (state) :bundle bundle
                                   :deadline-ms (:deadline-ms (state))}})))

(defn- settle! [host {:keys [command context]} event]
  (store/settle-command! (:store host) (get-in context [:state :session/id])
                         (or event (protocol/result-event command {:ignored true}))))

(deftest logically-wrong-results-and-incompatible-installations-are-rejected
  (let [host (demo/open-demo! (temp-dir))]
    (try
      (let [package (packages/save! (:store host) (get-in host [:worker :id]) "wrong-algorithm"
                                    manifest "(ns plugin) (defn check [_] {:violations []})")
            call (pending-call! host "wrong" "Task A direct check"
                                {:action "validate_package" :package-id (:package-id package) :expected-revision 0} [])
            result (driver/execute-command! (get-in call [:context :bundle]) (:command call) (:context call))
            evaluation (:result result)]
        (settle! host call result)
        (is (= :reject (:decision evaluation)))
        (is (= :evaluation/unexpected-result (get-in evaluation [:failures 0 :error/type])))
        (is (= :activation/evaluation-mismatch
               (:error/type (error-data #(manager/publish! host (:command call) (:context call)
                                                          (:package-id package) (:id evaluation) 0 :install)))))
        (is (= 0 (:revision (manager/capture! host))))
        (is (= :installation/incompatible
               (:error/type (error-data #(manager/prepare-installation
                                          host (assoc (store/active-installation (:store host))
                                                       :host-build-id "different-code")))))))
      (finally (app/close! host)))))

(deftest persistent-package-repair-install-continue-and-upgrade
  (let [directory (temp-dir)
        racing? (atom false)
        prepared (CountDownLatch. 2)
        host (demo/open-demo! directory
                              {:fault (fn [stage]
                                        (when (and @racing? (= :after-prepare stage))
                                          (.countDown prepared)
                                          (when-not (.await prepared 30 TimeUnit/SECONDS)
                                            (throw (ex-info "Publication barrier timed out" {})))))})]
    (try
      (is (= 3 (count (get-in @(:active host) [:runtime :root :harness/tools]))))
      (let [old-bundle (manager/capture! host)]
        (is (= :test/pause
               (:error/type
                (error-data #(app/run-task!
                              host "a" "Task A direct check"
                              {:before-execute (fn [command]
                                                 (when (= "install_package" (get-in command [:arguments :action]))
                                                   (throw (ex-info "Pause before publication" {:error/type :test/pause}))))})))))
        (let [state (app/session-state host "a")
              a {:command (:pending state) :context {:state state :bundle old-bundle
                                                       :deadline-ms (:deadline-ms state)}}
              args (get-in a [:command :arguments])
              rival (app/operate! host "rival-save"
                                  {:action "save_package" :manifest manifest
                                   :source (str (:source (packages/verify! (:store host) (:package-id args)
                                                                          (get-in host [:worker :id])))
                                                "\n;; A separately saved competing candidate.\n")})
              rival-id (get-in rival [:result :package-id])
              rival-check (app/operate! host "rival-validate"
                                        {:action "validate_package" :package-id rival-id :expected-revision 0})
              rival-args (assoc args :package-id rival-id :evaluation-id (get-in rival-check [:result :id]))
              a2 (pending-call! host "a2" "Task A direct check" rival-args [])
              publish (fn [{:keys [command context] :as call}]
                        (try
                          (manager/publish! host command context (get-in command [:arguments :package-id])
                                             (get-in command [:arguments :evaluation-id]) 0 :install)
                          {:session (get-in context [:state :session/id]) :status :applied}
                          (catch clojure.lang.ExceptionInfo e
                            (settle! host call (protocol/failed-event command e))
                            {:session (get-in context [:state :session/id]) :error (:error/type (ex-data e))})))
              _ (reset! racing? true)
              fa (future (publish a)) fb (future (publish a2))
              outcomes [(deref fa 60000 ::timeout) (deref fb 60000 ::timeout)]
              _ (reset! racing? false)
              winner (:session (first (filter #(= :applied (:status %)) outcomes)))]
          (is (= :accept (get-in rival-check [:result :decision])))
          (is (not= (:package-id args) rival-id))
          (is (= #{:applied :activation/stale-base} (set (map #(or (:status %) (:error %)) outcomes))))
          (is (= 1 (:revision (store/active-installation (:store host)))))
          (is (= (if (= winner "a") (:package-id args) rival-id)
                 (get-in (store/active-installation (:store host)) [:packages 0 :package-id])))
          (is (nil? (get-in old-bundle [:runtime :root :harness/tools "check_namespace_dependencies"])))
          (is (= ["direct"] (get-in (manager/capture! host)
                                     [:runtime :root :harness/tools "check_namespace_dependencies" :input-schema
                                      :properties :rule :properties :reachability :enum])))
          (is (= :activation/evaluation-mismatch
                 (:error/type (error-data #(manager/publish! host (:command a) (:context a)
                                                            (:package-id args) (:evaluation-id args) 1 :install)))))
          (let [accepted (store/active-installation (:store host))
                loser-id (if (= winner "a") rival-id (:package-id args))
                refreshed (app/operate! host "rival-revalidate"
                                        {:action "validate_package" :package-id loser-id :expected-revision 1})
                record (store/record (:store host) :evaluations (get-in refreshed [:result :id]))]
            (is (= :accept (get-in refreshed [:result :decision])))
            (is (= 1 (get-in record [:binding :base-revision])))
            (is (= accepted (store/active-installation (:store host)))))
          (is (= #{:reject :accept} (set (map :decision (store/records (:store host) :evaluations)))))
          ;; Publish B2 before consuming the B1 continuation. Its target stays B1.
          (let [ready (CountDownLatch. 1) release (CountDownLatch. 1)
                invoked (atom {}) original-invoke worker/invoke!
                old-package (get-in (store/active-installation (:store host)) [:packages 0 :package-id])]
            (with-redefs [worker/invoke!
                          (fn [runtime s package input context]
                            (when-let [session (get-in context [:state :session/id])]
                              (when (#{"pinned-x" "pinned-y"} session)
                                (swap! invoked assoc session package)))
                            (original-invoke runtime s package input context))]
              (let [x (future (app/run-task!
                               host "pinned-x" "Task X direct check"
                               {:before-execute
                                (fn [command]
                                  (when (= "check_namespace_dependencies" (:tool command))
                                    (.countDown ready)
                                    (when-not (.await release 180 TimeUnit/SECONDS)
                                      (throw (ex-info "Pinned turn barrier timed out" {})))))}))]
                (try
                  (is (.await ready 30 TimeUnit/SECONDS))
                  (let [b (app/run-task! host "b" "Task B transitive check"
                                         {:required-capabilities ["direct" "transitive"]})]
                    (is (= :completed (:status b)) (pr-str (select-keys b [:status :reason :reply])))
                    (is (= 2 (:revision (store/active-installation (:store host)))))
                    (is (some #(false? (get-in % [:benefit :old-satisfies?]))
                              (store/records (:store host) :evaluations))))
                  (finally (.countDown release)))
                (is (= :completed (:status (deref x 30000 ::timeout))))
                (is (= old-package (get @invoked "pinned-x")))
                (is (= 1 (:revision (app/session-state host "pinned-x"))))
                (is (= :completed (:status (app/run-task! host "pinned-y" "Task Y direct check"))))
                (is (= (get-in (store/active-installation (:store host)) [:packages 0 :package-id])
                       (get @invoked "pinned-y")))
                (is (not= (get @invoked "pinned-x") (get @invoked "pinned-y"))))))
          (let [a-result (app/resume! host winner)]
            (is (= :completed (:status a-result)))
            (is (= 1 (get-in a-result [:state :revision])))
            (is (= 2 (:revision (manager/capture! host))))
            (is (every? #(= :completed (:status %)) (store/continuations (:store host) winner)))
            (is (= 1 (count (store/continuations (:store host) winner))))
            (is (nil? (manager/claim-continuation! host winner (:state a-result)))))
          (is (some #(= :tool/skipped (:event/type %)) (store/events (:store host) "b")))))
      (finally (app/close! host)))
    (let [reused (fresh-jvm directory "reuse")]
      (is (= :completed (:status reused)))
      (is (= 2 (:revision reused)))
      (is (= (:packages-before reused) (:packages-after reused)))
      (is (= 2 (count (:violations (files/decode (:reply reused)))))))
    ;; Rollback re-runs the old artifact's suite under the current policy.
    (let [host (demo/open-demo! directory)]
      (try
        (let [args {:action "rollback" :target-revision 1 :expected-revision 2}
              guard (pending-call! host "rollback-guard" "Task A direct check" args ["transitive"])
              refused (driver/execute-command! (get-in guard [:context :bundle]) (:command guard) (:context guard))
              _ (settle! host guard refused)
              old-bundle (manager/capture! host)
              result (app/operate! host "rollback" args)]
          (is (= :activation/task-capabilities (get-in refused [:result :error :code])))
          (is (= :completed (:status result)))
          (is (= 0 (get-in result [:state :model-requests])))
          (is (= 2 (count (:turns result))))
          (is (not-any? #(= :model/requested (:event/type %)) (store/events (:store host) "rollback")))
          (is (= 3 (:revision (store/active-installation (:store host)))))
          (is (= :rollback (:reason (store/active-installation (:store host)))))
          (is (= ["direct" "transitive"] (get-in old-bundle
                                                  [:runtime :root :harness/tools "check_namespace_dependencies"
                                                   :input-schema :properties :rule :properties :reachability :enum])))
          (is (= :completed (:status (app/resume! host "rollback"))))
          (let [seen (atom nil) original-invoke worker/invoke!
                expected (get-in (store/installation (:store host) 1) [:packages 0 :package-id])]
            (with-redefs [worker/invoke!
                          (fn [runtime s package input context]
                            (when (= "rollback-use" (get-in context [:state :session/id])) (reset! seen package))
                            (original-invoke runtime s package input context))]
              (is (= :completed (:status (app/run-task! host "rollback-use" "Task rollback direct check")))))
            (is (= expected @seen))
            (is (= 3 (:revision (app/session-state host "rollback-use"))))))
        (finally (app/close! host))))))

(deftest rejected-candidates-preserve-the-installed-checker
  (let [host (demo/open-demo! (temp-dir) {:model-plugin (demo/model-plugin {:reject-first? false})})]
    (try
      (is (= :completed (:status (app/run-task! host "baseline" "Task A direct check"))))
      (let [installed (store/active-installation (:store host))]
        (doseq [[label source expected]
                [["syntax" "(ns plugin) (defn check [" :worker/candidate-exception]
                 ["logic" "(ns plugin) (defn check [_] {:violations []})" :evaluation/unexpected-result]
                 ["loop" "(ns plugin) (defn check [_] (while true))" :worker/timeout]
                 ["output" "(ns plugin) (defn check [_] (dotimes [_ 300000] (println \"excess output\")) {:violations []})" :worker/output-limit]
                 ["host-access" "(ns plugin) (defn check [_] (slurp \"/home/forbidden-host-file\") {:violations []})" :worker/candidate-exception]]]
          (let [saved (app/operate! host (str label "-save") {:action "save_package" :manifest manifest :source source})
                package-id (get-in saved [:result :package-id])
                checked (app/operate! host (str label "-validate")
                                       {:action "validate_package" :package-id package-id :expected-revision 1})
                evaluation (:result checked)
                refused (app/operate! host (str label "-install")
                                       {:action "install_package" :package-id package-id
                                        :evaluation-id (:id evaluation) :expected-revision 1})]
            (is (= :reject (:decision evaluation)) label)
            (is (= expected (get-in evaluation [:failures 0 :error/type])) label)
            (is (= :failed (:status refused)) label)
            (is (= installed (store/active-installation (:store host))) label)
            (is (= :completed (:status (app/run-task! host (str label "-old") "Task old direct check"))) label))))
      (finally (app/close! host)))))

(deftest exhausted-package-budget-ends-the-task-without-another-model-call
  (let [host (demo/open-demo! (temp-dir))]
    (try
      (let [result (app/run-task! host "budget" "Task A direct check" {:limits {:max-candidates 1}})]
        (is (= :incomplete (:status result)))
        (is (= :candidate-budget (:reason result)))
        (is (= 4 (get-in result [:state :model-requests])))
        (is (= 1 (get-in result [:state :candidate-count])))
        (is (= 1 (count (store/records (:store host) :packages))))
        (is (= [:reject] (mapv :decision (store/records (:store host) :evaluations))))
        (is (= 0 (:revision (store/active-installation (:store host))))))
      (finally (app/close! host)))))

(deftest unlimited-budgets-survive-package-activation-and-store-reopen
  (let [directory (temp-dir) calls (atom 0) candidates (atom 0)
        plugin (demo/model-plugin {:reject-first? false})
        original (get-in plugin [:adapters :demo/scripted])
        plugin (assoc-in plugin [:adapters :demo/scripted]
                         (fn [request]
                           (let [n (swap! calls inc)]
                             (if (<= n 31)
                               {:type :tool-call :tool "runtime_inspect" :call/id (str "inspect-" n)
                                :arguments {:section "authoring"}}
                               (let [response (original request)]
                                 (if (and (= "save_package" (get-in response [:calls 0 :arguments :action]))
                                          (<= (swap! candidates inc) 4))
                                   (assoc-in response [:calls 0 :arguments :source] "(ns plugin) (defn check [")
                                   response))))))
        options {:model-plugin plugin :model-build-id "unlimited-test-v1"}
        unlimited {:max-model-requests nil :max-candidates nil :task-timeout-ms nil :model-timeout-ms nil}
        host (demo/open-demo! directory options)]
    (try
      (let [result (app/run-task! host "unlimited" "Task A direct check" {:limits unlimited})
            starts (filter #(= :turn/start (:event/type %)) (store/events (:store host) "unlimited"))]
        (is (= :completed (:status result)))
        (is (> (get-in result [:state :model-requests]) 30))
        (is (= 5 (get-in result [:state :candidate-count])))
        (is (= 2 (count starts)))
        (is (every? #(and (nil? (:deadline-ms %)) (= unlimited (select-keys (:limits %) (keys unlimited)))) starts))
        (is (= [:completed] (mapv :status (store/continuations (:store host) "unlimited")))))
      (finally (app/close! host)))
    (let [host (demo/open-demo! directory options) before @calls]
      (try
        (is (= :completed (:status (app/resume! host "unlimited"))))
        (is (= before @calls))
        (is (= unlimited (select-keys (:limits (app/session-state host "unlimited")) (keys unlimited))))
        (is (= 5 (count (store/records (:store host) :packages))))
        (finally (app/close! host))))))

(deftest compatible-provider-configuration-reopens-without-credentials
  (http/with-server
    #(http/respond % 200 {:choices [{:finish_reason "stop" :message {:content "local done"}}]})
    (fn [url]
      (let [directory (temp-dir) workspace (temp-dir)
            provider {:kind "openai-compatible" :base-url url :allow-http? true :model "local-model"}
            host (app/open! {:directory directory :workspace workspace :provider provider})]
        (try
          (is (= "local done" (:reply (app/run-task! host "local" "hello"
                                                    {:limits {:task-timeout-ms nil :model-timeout-ms nil}}))))
          (finally (app/close! host)))
        (let [host (app/open! {:directory directory})]
          (try
            (is (= provider (get-in host [:config :provider])))
            (is (= "openai-compatible-v1" (get-in host [:config :model-build-id])))
            (is (= :completed (:status (app/resume! host "local"))))
            (is (= "local done" (:reply (app/run-task! host "local-again" "hello again"))))
            (finally (app/close! host))))))))

(deftest committed-publication-recovers-once-in-a-new-jvm
  (let [directory (temp-dir)
        fired (atom false)
        host (demo/open-demo!
              directory {:model-plugin (demo/model-plugin {:reject-first? false})
                         :fault (fn [stage]
                                  (when (and (= :after-commit stage) (compare-and-set! fired false true))
                                    (throw (ex-info "Injected crash after SQLite commit" {:error/type :test/crash}))))})]
    (try
      (is (some? (error-data #(app/run-task! host "crash" "Task A direct check"
                                            {:limits {:max-model-requests 6}}))))
      (is (= 1 (:revision (store/active-installation (:store host)))))
      (is (= 0 (:revision @(:active host))))
      (is (= :activation/rebuild-required (:error/type (error-data #(manager/capture! host)))))
      (is (= [:pending] (mapv :status (store/continuations (:store host) "crash"))))
      (finally (app/close! host)))
    (let [resumed (fresh-jvm directory "resume" "crash")]
      (is (= :completed (:status resumed)))
      (is (= 1 (:revision resumed))))
    (let [host (demo/open-demo! directory)]
      (try
        (is (= 6 (:model-requests (app/session-state host "crash"))))
        (is (= [:completed] (mapv :status (store/continuations (:store host) "crash"))))
        (is (= 2 (count (filter #(= :turn/start (:event/type %)) (store/events (:store host) "crash")))))
        (is (= 1 (count (store/records (:store host) :packages))))
        (is (= :completed (:status (app/resume! host "crash"))))
        (is (= 1 (:revision (store/active-installation (:store host)))))
        (finally (app/close! host))))))
