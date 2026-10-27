(ns ca.jhuo.harness.execution-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [error-data temp-dir]]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn bundle [model tool & [hook]]
  (runtime/prepare-harness
   seed/host
   (seed/catalog
    [{:plugin/id :test/model :program seed/empty-program
      :handlers (if hook {:test/hook hook} {})
      :contributions (cond-> {:model {:target :harness/models
                                      :value {:key :test :value {:adapter :test/model}}}
                              :tool {:target :harness/tools
                                     :value {:key "tool" :value {:adapter :test/tool
                                                                 :input-schema (contracts/object-schema
                                                                                {:x {:type "integer"}} [:x])
                                                                 :output-schema {:type "integer"}}}}}
                       hook (assoc :hook {:target :harness/hooks :value {:handler :test/hook}}))
      :adapters {:test/model model :test/tool tool}}])))

(deftest nil-budgets-allow-long-turns-and-still-cancel
  (let [calls (atom 0)
        b (bundle (fn [_]
                    (let [n (swap! calls inc)]
                      (if (<= n 35)
                        {:type :tool-call :tool "tool" :call/id (str n) :arguments {:x n}}
                        {:type :final :content "done"})))
                  (fn [{:keys [command]}] (get-in command [:arguments :x])))
        limits {:max-model-requests nil :task-timeout-ms nil :model-timeout-ms nil}
        tick (atom 0)
        result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "long task"}
                                 {:limits limits :clock #(swap! tick + 700001)})]
    (is (= :completed (:status result)))
    (is (= 36 @calls))
    (is (nil? (get-in result [:state :deadline-ms])))
    (is (= (:state result) (agent/replay nil (:events result))))
    (let [entered (promise)
          blocking (bundle (fn [_] (deliver entered true) (Thread/sleep 30000)) identity)
          result (driver/run-turn! blocking agent/initial-state {:event/type :user/message :content "cancel"}
                                   {:limits limits :cancelled? #(realized? entered)})]
      (is (= [:incomplete :cancelled] ((juxt :status :reason) result))))))

(deftest process-without-wall-deadline-exits-or-cancels
  (is (= [:exited 0 "ready"] ((juxt :status :exit :stdout)
                                (process/run! {:argv ["sh" "-c" "printf ready"] :timeout-ms nil}))))
  (let [started (System/nanoTime)
        result (process/run! {:argv ["sh" "-c" "exec sleep 30"] :timeout-ms nil
                              :cancelled? #(> (- (System/nanoTime) started) 100000000)})]
    (is (= :cancelled (:status result)))
    (is (some? (:exit result)))))

(defspec generated-legal-turns-replay-without-effects-and-reject-late-attempts 100
  (prop/for-all [values (gen/vector gen/small-integer 1 8)
                cancel-at (gen/choose 0 8)]
    (let [calls (atom 0) effects (atom []) cancelled (atom false)
          b (bundle (fn [_]
                      (if (= 1 (swap! calls inc))
                        {:type :tool-calls :calls (mapv (fn [i x] {:tool "tool" :call/id (str i) :arguments {:x x}})
                                                       (range) values)}
                        {:type :final :content "done"}))
                    (fn [{:keys [command]}]
                      (let [x (get-in command [:arguments :x])]
                        (swap! effects conj x)
                        (when (= cancel-at (count @effects)) (reset! cancelled true)) x)))
          result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "generated"}
                                   {:cancelled? #(deref cancelled)})
          observed [@calls @effects]
          events (:events result)
          replayed (agent/replay {:adapters {:any #(throw (ex-info "Replay performed I/O" {}))}} events)
          requested (first (filter #(= :tool/requested (:event/type %)) events))
          prefix (take-while #(not= (:event/id requested) (:event/id %)) events)
          waiting (agent/apply-event (reduce agent/apply-event agent/initial-state prefix) requested)
          late (assoc (protocol/result-event (:command requested) 7) :attempt 999)]
      (and (= (:state result) replayed)
           (= observed [@calls @effects])
           (= (vec (take (if (pos? cancel-at) (min cancel-at (count values)) (count values)) values)) @effects)
           (= 1 (count (set (map :bundle-id (filter #(= :turn/start (:event/type %)) events)))))
           (= :stale-or-unexpected-result (:reason (error-data #(agent/apply-event waiting late))))))))

(deftest multi-step-and-batched-calls-are-serial-and-errors-are-feedback
  (let [requests (atom 0) executed (atom [])
        b (bundle
           (fn [{:keys [command]}]
             (let [n (swap! requests inc)]
               (case n
                 1 {:type :tool-calls :calls [{:tool "tool" :call/id "a" :arguments {:x 1}}
                                              {:tool "tool" :call/id "b" :arguments {:x "invalid"}}]}
                 2 (do (is (= :schema/invalid (get-in (last (:messages command)) [:content :error :code])))
                       {:type :tool-call :tool "tool" :call/id "c" :arguments {:x 3}})
                 3 {:type :tool-call :tool "tool" :call/id "d" :arguments {:x 4}}
                 {:type :final :content "done"})))
           (fn [{:keys [command]}] (let [x (get-in command [:arguments :x])] (swap! executed conj x) x)))
        result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "work"})]
    (is (= :completed (:status result)))
    (is (= [1 3 4] @executed))
    (is (= 4 @requests))
    (is (= (:state result) (agent/replay nil (:events result))))
    (is (= 4 (count (filter #(= :tool/result (:event/type %)) (:events result)))))))

(deftest recovery-does-not-call-hooks-and-commands-have-repeatable-identities
  (let [hooks (atom 0)
        b (bundle (constantly {:type :final :content "done"}) identity
                  (fn [c] (swap! hooks inc) (update c :system str " context")))
        result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "hello"})]
    (reset! hooks 0)
    (is (= (:state result) (agent/replay {:handler-registry {:test/hook #(throw (Exception.))}} (:events result))))
    (is (zero? @hooks))
    (let [s (reduce agent/apply-event agent/initial-state (take 2 (:events result)))
          one (agent/decide (runtime/runtime-view b) s)
          two (agent/decide (runtime/runtime-view b) s)]
      (is (= one two))
      (is (string? (:command/id one))))))

(deftest stale-results-and-reused-call-ids-are-rejected
  (let [b (bundle (constantly {:type :tool-call :tool "tool" :call/id "repeat" :arguments {:x 1}})
                  (constantly 1))
        result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "hello"})
        requested (first (filter #(= :model/requested (:event/type %)) (:events result)))
        prefix (take-while #(not= (:event/id requested) (:event/id %)) (:events result))
        waiting (agent/apply-event (reduce agent/apply-event agent/initial-state prefix) requested)
        late (assoc (protocol/result-event (:command requested) {:type :final :content "late"}) :attempt 99)]
    (is (= :failed (:status result)))
    (is (= :stale-or-unexpected-result (:reason (error-data #(agent/apply-event waiting late)))))))

(deftest budgets-cancellation-and-adapter-deadlines-terminate
  (let [calls (atom 0)
        b (bundle (fn [_] {:type :tool-call :tool "tool" :call/id (str (swap! calls inc)) :arguments {:x 1}})
                  (constantly 1))
        result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "loop"}
                                 {:limits {:max-model-requests 3}})]
    (is (= :model-budget (:reason result)))
    (is (= 3 @calls))
    (is (= :incomplete (:status result))))
  (let [called (atom false)
        b (bundle (fn [_] (reset! called true) {:type :final :content "bad"}) identity)
        result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "cancel"}
                                 {:cancelled? (constantly true)})]
    (is (= :cancelled (:reason result)))
    (is (false? @called)))
  (let [b (bundle (fn [_] (Thread/sleep 5000) {:type :final :content "late"}) identity)
        result (driver/run-turn! b agent/initial-state {:event/type :user/message :content "timeout"}
                                 {:limits {:model-timeout-ms 25}})]
    (is (= :adapter/timeout (get-in result [:state :failure :code])))))

(deftest restart-retries-the-recorded-tool-snapshot-without-reading-again
  (with-open [s (store/open! (temp-dir))]
    (let [source (atom 1) reads (atom 0) seen (atom nil)
          b (bundle (fn [{:keys [command]}]
                      (if (some #(= :tool (:role %)) (:messages command))
                        {:type :final :content "done"}
                        {:type :tool-call :tool "tool" :call/id "snapshot" :arguments {:x 1}}))
                    (fn [{:keys [command]}] (reset! seen (:tool/input command)) (:tool/input command)))
          b (-> b
                (assoc-in [:runtime :root :harness/tools "tool" :prepare-adapter] :test/snapshot)
                (assoc-in [:adapter-registry :test/snapshot] (fn [_] (swap! reads inc) @source)))
          options {:session-id "snapshot-session"
                   :record! #(store/record-event! s "snapshot-session" %)
                   :events-since! (fn [seq-no] (filterv #(> (:event/seq %) seq-no) (store/events s "snapshot-session")))
                   :with-transaction! (fn [f] (store/transaction! s (fn [_] (f))))}]
      (is (thrown? Exception
                   (driver/run-turn! b agent/initial-state {:event/type :user/message :content "read"}
                                     (assoc options :before-execute
                                            #(when (= :tool/invoke (:command/type %))
                                               (throw (Exception. "process interrupted")))))))
      (reset! source 2)
      (store/interrupt-commands! s "snapshot-session")
      (let [state (agent/replay nil (store/events s "snapshot-session"))
            result (driver/continue-turn! b state options)]
        (is (= :completed (:status result)))
        (is (= 1 @reads))
        (is (= 1 @seen))
        (is (= [1 2] (mapv #(get-in % [:command :attempt])
                           (filter #(= :tool/requested (:event/type %)) (store/events s "snapshot-session")))))))))

(deftest start-and-input-are-one-transaction
  (with-open [s (store/open! (temp-dir))]
    (let [b (bundle (constantly {:type :final :content "unused"}) identity)]
      (is (thrown? Exception
                   (driver/run-turn! b agent/initial-state {:event/type :user/message :content "x"}
                                     {:session-id "atomic"
                                      :with-transaction! (fn [f] (store/transaction! s (fn [_] (f))))
                                      :record! (fn [event]
                                                 (when (= :user/message (:event/type event))
                                                   (throw (Exception. "input write failed")))
                                                 (store/record-event! s "atomic" event))})))
      (is (empty? (store/events s "atomic"))))))

(deftest explicit-operator-actions-do-not-invent-model-conversation
  (let [b (bundle (fn [_] (throw (Exception. "Operator must not call the model")))
                  (fn [{:keys [command]}] (get-in command [:arguments :x])))
        result (driver/run-turn! b agent/initial-state
                                 {:event/type :operator/invoke
                                  :call {:tool "tool" :call/id "operator-call" :arguments {:x 7}}}
                                 {:mode :operator :limits {:max-model-requests 0}})]
    (is (= :completed (:status result)))
    (is (= 7 (get-in result [:state :operator-result])))
    (is (empty? (get-in result [:state :messages])))
    (is (zero? (get-in result [:state :model-requests])))
    (is (= (:state result) (agent/replay nil (:events result))))
    (let [failed (driver/run-turn! b agent/initial-state
                                   {:event/type :operator/invoke
                                    :call {:tool "tool" :call/id "bad-operator-call" :arguments {:x "bad"}}}
                                   {:mode :operator})]
      (is (= :failed (:status failed)))
      (is (= :schema/invalid (get-in failed [:state :operator-result :error :code]))))))
