(ns ca.jhuo.harness.middleware-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.composition :as composition]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [error-data temp-dir]]
            [clojure.test :refer [deftest is testing]])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- fragment [id adapters handlers contributions]
  {:plugin/id id :program seed/empty-program :handlers handlers
   :adapters adapters :contributions contributions})

(defn- layer [command-type adapter & [prepare]]
  {:target :harness/middleware
   :value (cond-> {:command/type command-type :adapter adapter}
            prepare (assoc :prepare prepare))})

(defn- fixtures [model tool tool-options model-options]
  (fragment :test/fixture {:test/model model :test/tool tool}
            {:test/hook #(update % :system str "|hook")
             :test/envelope (fn [{:keys [command]}] {:system (:system command)})}
            {:hook {:target :harness/hooks :value {:handler :test/hook}}
             :model {:target :harness/models
                     :value {:key :test :value (merge {:adapter :test/model :prepare-request :test/envelope} model-options)}}
             :tool {:target :harness/tools
                    :value {:key "test_tool"
                            :value (merge {:adapter :test/tool :output-schema {:type "integer"}
                                           :input-schema (contracts/object-schema {:x {:type "integer"}} [:x])}
                                          tool-options)}}}))

(defn- model-with-tool [{:keys [command]}]
  (if (= :tool (:role (last (:messages command))))
    {:type :final :content "done"}
    {:type :tool-call :tool "test_tool" :call/id "call" :arguments {:x 1}}))

(def ^:private tool-command
  {:command/type :tool/invoke :command/id "call-1" :request/id "call-1/1"
   :attempt 1 :tool "test_tool" :call/id "call" :arguments {:x 1}})

(def ^:private input {:event/type :user/message :content "work"})

(defn- prepared [& plugins]
  (runtime/prepare-harness seed/host (seed/catalog plugins)))

(defn- store-options [s session-id]
  {:session-id session-id
   :record! #(store/record-event! s session-id %)
   :events-since! #(store/events-since s session-id %)})

(deftest ordered-middleware-wraps-the-actual-adapters-and-freezes-prepared-requests
  (with-open [s (store/open! (temp-dir))]
    (let [trace (atom [])
          active (atom nil)
          logged? (fn [command]
                    (is (= command (:command (store/command s (:command/id command)))))
                    (is (= "old" (:bundle-id command))))
          fixture (-> (fixtures (fn [{:keys [command] :as request}]
                                  (logged? command)
                                  (is (.endsWith ^String (get-in command [:provider/request :system]) "|hook|outer|inner"))
                                  (swap! trace conj :model-effect)
                                  (model-with-tool request))
                                (fn [{:keys [command]}]
                                  (logged? command)
                                  (swap! trace conj [:tool-effect (:tool/input command)])
                                  (get-in command [:tool/input :x]))
                                {:prepare-adapter :test/snapshot} {})
                      (assoc-in [:adapters :test/snapshot] (fn [{:keys [command]}] (:arguments command))))
          outer (fragment :test/outer
                          {:test/outer-model (fn [_ next!]
                                               (let [response (next!)]
                                                 (if (= :final (:type response))
                                                   (update response :content str "!") response)))
                           :test/outer-tool (fn [_ next!]
                                              (swap! trace conj :outer-enter)
                                              (let [value (next!)]
                                                (swap! trace conj :outer-leave)
                                                (* 2 value)))}
                          {:test/prepare-model (fn [c] {:system (str (:system c) "|outer")})
                           :test/prepare-tool (fn [c] {:arguments (update (:arguments c) :x inc)})}
                          {:model (layer :model/request :test/outer-model :test/prepare-model)
                           :tool (layer :tool/invoke :test/outer-tool :test/prepare-tool)})
          inner (fragment :test/inner
                          {:test/inner-tool (fn [_ next!]
                                              (swap! trace conj :inner-enter)
                                              (let [value (next!)]
                                                (swap! trace conj :inner-leave)
                                                (+ 3 value)))
                           :test/inner-model (fn [_ next!] (next!))}
                          {:test/prepare-inner-model (fn [c] {:system (str (:system c) "|inner")})}
                          {:model (layer :model/request :test/inner-model :test/prepare-inner-model)
                           :tool (assoc (layer :tool/invoke :test/inner-tool) :order -1)})
          catalog (seed/catalog [fixture outer inner])
          old (assoc (runtime/prepare-harness seed/host catalog) :bundle-id "old")
          _ (reset! active old)
          options (assoc (store-options s "ordered") :before-execute
                         #(when (= :tool/invoke (:command/type %))
                            (runtime/publish! active seed/host (composition/remove-plugin catalog :test/outer))))
          result (driver/run-turn! @active agent/initial-state input options)]
      (is (= :completed (:status result)))
      (is (= "done!" (:reply result)))
      (is (= [:model-effect :outer-enter :inner-enter [:tool-effect {:x 2}]
              :inner-leave :outer-leave :model-effect] @trace))
      (is (= 10 (:result (first (filter #(= :tool/result (:event/type %)) (:events result))))))
      (is (= (:state result) (agent/replay (store/events s "ordered"))))
      (is (= [{:command/type :tool/invoke :adapter :test/inner-tool}
              {:command/type :model/request :adapter :test/inner-model :prepare :test/prepare-inner-model}]
             (get-in @active [:runtime :root :harness/middleware])))
      (is (not (contains? (:adapter-registry @active) :test/outer-tool)))
      (is (= {:x 1} (:arguments (driver/prepare-command @active tool-command)))))))

(deftest middleware-can-veto-an-effect-and-handle-an-adapter-exception
  (let [calls (atom 0)
        fixture (fixtures model-with-tool (fn [_]
                                            (swap! calls inc)
                                            (throw (ex-info "Fail" {:error/type :test/failure}))) {} {})
        escaped (atom nil)
        make-bundle (fn [around]
                      (prepared fixture
                                (fragment :test/around {:test/around around} {}
                                          {:around (layer :tool/invoke :test/around)})))
        short (make-bundle (fn [_ next!] (reset! escaped next!) 7))
        invalid (make-bundle (fn [_ _] "invalid"))
        handled (make-bundle (fn [_ next!]
                               (try (next!) (catch Exception e
                                              (is (= :test/failure (:error/type (ex-data e))))
                                              9))))]
    (is (= 7 (:result (driver/execute-command! short tool-command))))
    (is (= :middleware/next-closed (:error/type (error-data @escaped))))
    (is (= :schema/invalid (get-in (driver/execute-command! invalid tool-command) [:result :error :code])))
    (is (= 0 @calls))
    (is (= 9 (:result (driver/execute-command! handled tool-command))))
    (is (= 1 @calls))))

(deftest repeated-or-concurrent-next-delegates-once
  (let [calls (atom 0)
        fixture (fixtures model-with-tool (fn [_] (swap! calls inc) 10) {} {})
        make-bundle (fn [around]
                      (prepared fixture (fragment :test/around {:test/around around} {}
                                                  {:around (layer :tool/invoke :test/around)})))
        repeated (make-bundle (fn [_ next!] (next!) (next!)))
        concurrent (make-bundle (fn [_ next!]
                                  (let [gate (promise)
                                        call (fn [] @gate
                                               (try (next!) (catch Exception e (:error/type (ex-data e)))))
                                        first (future (call))
                                        second (future (call))]
                                    (deliver gate true)
                                    (is (= #{10 :middleware/next-already-called} #{@first @second}))
                                    10)))]
    (is (= :middleware/next-already-called
           (get-in (driver/execute-command! repeated tool-command) [:result :error :code])))
    (is (= 1 @calls))
    (is (= 10 (:result (driver/execute-command! concurrent tool-command))))
    (is (= 2 @calls))))

(deftest settlement-awaits-a-delegate-that-claimed-next-before-return
  (let [adapter-started (promise)
        callback-returning (promise)
        release (promise)
        fixture (fixtures model-with-tool (fn [_] (deliver adapter-started true) @release 10) {} {})
        b (prepared fixture
                    (fragment :test/around
                              {:test/around (fn [_ next!]
                                              (future (next!))
                                              (deref adapter-started 5000 nil)
                                              (deliver callback-returning true)
                                              12)}
                              {} {:around (layer :tool/invoke :test/around)}))
        execution (future (driver/execute-command! b tool-command))]
    (try
      (is (true? (deref callback-returning 5000 nil)))
      (is (= ::waiting (deref execution 100 ::waiting)))
      (finally (deliver release true)))
    (is (= 12 (:result (deref execution 5000 nil))))))

(deftest cancellation-closes-a-delegate-even-when-a-callback-ignores-interruption
  (let [started (promise)
        may-call (CountDownLatch. 1)
        cancelled? (atom false)
        rejection (promise)
        calls (atom 0)
        b (prepared (fixtures model-with-tool (fn [_] (swap! calls inc)) {} {})
                    (fragment :test/around
                              {:test/around (fn [_ next!]
                                              (deliver started true)
                                              (loop []
                                                (when (= :interrupted (try (.await may-call 5 TimeUnit/SECONDS)
                                                                          (catch InterruptedException _ :interrupted)))
                                                  (recur)))
                                              (deliver rejection (error-data next!)))}
                              {} {:around (layer :tool/invoke :test/around)}))
        execution (future (driver/execute-command! b tool-command {:cancelled? #(deref cancelled?)}))]
    (try
      (is (true? (deref started 5000 nil)))
      (reset! cancelled? true)
      (is (= :task/cancelled (get-in (deref execution 5000 nil) [:result :error :code])))
      (finally (.countDown may-call)))
    (is (= :middleware/next-closed (:error/type (deref rejection 5000 nil))))
    (is (zero? @calls))))

(deftest preparation-rejects-effect-identity-changes-and-missing-references
  (let [fixture (fixtures model-with-tool identity {} {})
        plugin (fragment :test/around {:test/around (fn [_ next!] (next!))}
                         {:test/bad-patch (constantly {:tool "different" :request/id "changed"})}
                         {:around (layer :tool/invoke :test/around :test/bad-patch)})
        b (prepared fixture plugin)
        command (driver/prepare-command b tool-command)]
    (is (= tool-command (dissoc command :preparation/error)))
    (is (= :middleware/invalid-patch (get-in command [:preparation/error :code])))
    (doseq [kind [:prepare :adapter]]
      (let [broken (assoc-in plugin [:contributions :around :value kind] :test/missing)
            error (error-data #(prepared fixture broken))]
        (is (= :harness/reference-missing (:error/type error)))
        (is (= :harness/middleware (:target error)))))))

(deftest bad-request-patches-record-a-preparation-error-before-dispatch
  (doseq [[type requested patch error]
          [[:tool/invoke :tool/requested {:arguments {:x identity}} :schema/json]
           [:model/request :model/requested {:system 17} :middleware/invalid-patch]
           [:model/request :model/requested {:messages [{:role :user :content (Object.)}]} :schema/json]
           [:model/request :model/requested {:messages ["missing role"]} :middleware/invalid-patch]]]
    (with-open [s (store/open! (temp-dir))]
      (let [fixture (-> (fixtures (if (= type :model/request)
                                    (fn [_] (throw (AssertionError. "Invalid model request reached adapter")))
                                    model-with-tool)
                                  (fn [_] (throw (AssertionError. "Invalid tool request reached adapter"))) {} {})
                        (update-in [:contributions :tool :value :value] dissoc :input-schema))
            b (prepared fixture
                        (fragment :test/around {:test/around (fn [_ next!] (next!))}
                                  {:test/prepare (constantly patch)}
                                  {:around (layer type :test/around :test/prepare)}))
            _ (driver/run-turn! b agent/initial-state input (store-options s "invalid"))
            commands (filter #(= requested (:event/type %)) (store/events s "invalid"))]
        (is (= [error] (mapv #(get-in % [:command :preparation/error :code]) commands)))))))

(deftest interrupted-effects-reconcile-the-same-prepared-input-without-middleware
  (with-open [s (store/open! (temp-dir))]
    (let [commands (atom [])
          calls (atom [])
          fixture (-> (fixtures model-with-tool
                                (fn [{:keys [command]}] (swap! commands conj command) 4)
                                {:managed? true :recovery :reconcile
                                 :recover-adapter :test/recover :prepare-adapter :test/snapshot} {})
                      (update :adapters assoc
                              :test/recover (fn [{:keys [command]}] (swap! commands conj command) 4)
                              :test/snapshot (fn [{:keys [command]}] (:arguments command))))
          b (prepared fixture
                      (fragment :test/around {:test/around (fn [_ next!] (swap! calls conj :around) (next!))}
                                {:test/prepare (fn [c] (swap! calls conj :prepare) {:arguments (update (:arguments c) :x inc)})}
                                {:around (layer :tool/invoke :test/around :test/prepare)}))
          options (store-options s "recovery")]
      (is (thrown? Exception
                   (driver/run-turn! b agent/initial-state input
                                     (assoc options :after-execute
                                            (fn [command _]
                                              (when (= :tool/invoke (:command/type command))
                                                (throw (Exception. "Interrupted"))))))))
      (store/interrupt-commands! s "recovery")
      (is (= :completed (:status (driver/continue-turn! b (agent/replay (store/events s "recovery")) options))))
      (is (= [:prepare :around] @calls))
      (let [[original retry] @commands]
        (is (= [1 2] (mapv :attempt @commands)))
        (is (= {:x 2} (:tool/input original)))
        (is (= (dissoc original :attempt :request/id) (dissoc retry :attempt :request/id)))
        (is (not= (:request/id original) (:request/id retry)))))))

(deftest atomic-activation-receipts-survive-result-replacement-and-middleware-failure
  (doseq [after [(constantly 99) (fn [_] (throw (Exception. "Post-effect failure")))]]
    (with-open [s (store/open! (temp-dir))]
      (let [receipt {:bundle-id "activated"}
            fixture (fixtures model-with-tool
                              (fn [{:keys [command]}]
                                (let [result (protocol/->ActivationResult 6 receipt)]
                                  (store/settle-command! s "activation" (protocol/result-event command result))
                                  result))
                              {:managed? true} {})
            b (prepared fixture
                        (fragment :test/around {:test/around (fn [_ next!] (after (next!)))} {}
                                  {:around (layer :tool/invoke :test/around)}))
            result (driver/run-turn! b agent/initial-state input (store-options s "activation"))]
        (is (= :updated (:status result)))
        (is (= receipt (:activation result)))
        (is (= [{:result 6 :activation receipt}]
               (mapv #(select-keys % [:result :activation])
                     (filter #(= :tool/result (:event/type %)) (store/events s "activation"))))))))
  (testing "middleware cannot construct synthetic activation"
    (let [b (prepared (fixtures model-with-tool identity {} {})
                      (fragment :test/around {:test/around (fn [_ _] (protocol/->ActivationResult 1 {}))} {}
                                {:around (layer :tool/invoke :test/around)}))]
      (is (= :middleware/invalid-activation
             (get-in (driver/execute-command! b tool-command) [:result :error :code]))))))

(deftest an-adapter-failure-after-commit-cannot-be-replaced-with-another-durable-result
  (with-open [s (store/open! (temp-dir))]
    (let [receipt {:bundle-id "activated"}
          fixture (fixtures model-with-tool
                            (fn [{:keys [command]}]
                              (store/settle-command! s "committed"
                                                     (protocol/result-event command (protocol/->ActivationResult 6 receipt)))
                              (throw (ex-info "Interrupted after commit" {:error/type :test/interrupted})))
                            {:managed? true} {})
          b (prepared fixture
                      (fragment :test/around {:test/around (fn [_ next!]
                                                            (try (next!) (catch Exception _ 99)))} {}
                                {:around (layer :tool/invoke :test/around)}))
          result (error-data #(driver/run-turn! b agent/initial-state input (store-options s "committed")))
          events (store/events s "committed")]
      (is (= :command/result-conflict (:error/type result)))
      (is (= [{:result 6 :activation receipt}]
             (mapv #(select-keys % [:result :activation]) (filter #(= :tool/result (:event/type %)) events))))
      (is (= receipt (:activation (agent/replay events)))))))
