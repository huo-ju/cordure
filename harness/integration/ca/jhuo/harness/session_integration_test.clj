(ns ca.jhuo.harness.session-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.cli :as cli]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.session-fixture :as fixture]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is]])
  (:import [java.io BufferedReader PipedReader PipedWriter StringWriter]))

(defn- model-plugin [model]
  {:plugin/id :test/session-model :program seed/empty-program :handlers {}
   :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/model}}}}
   :adapters {:test/model model}})

(defn- open! [directory plugin]
  (app/open! {:directory (str (.resolve directory "store")) :workspace (str directory)
              :model-build-id "session-controls-fixture-v1" :model-plugin plugin}))

(defn- wait-for [p] (deref p 20000 ::timed-out))

(deftest steering-waits-for-the-tool-batch-and-follow-ups-get-a-new-task
  (let [directory (temp-dir) entered (promise) release (promise) requests (atom []) observed (atom [])
        plugin (-> (model-plugin
                    (fn [{:keys [command]}]
                      (swap! requests conj command)
                      (if (= "goal" (:content (last (:messages command))))
                        {:type :tool-calls :calls [{:tool "observe" :call/id "one" :arguments {}}
                                                  {:tool "observe" :call/id "two" :arguments {}}]}
                        {:type :final :content (str "done: " (:content (last (:messages command))))})))
                   (assoc-in [:contributions :observation]
                             {:target :harness/tools :value {:key "observe" :value {:adapter :test/observe}}})
                   (assoc-in [:adapters :test/observe]
                             (fn [{:keys [command context]}]
                               (swap! observed conj {:id (:call/id command)
                                                     :messages (get-in context [:state :messages])})
                               (when (= "one" (:call/id command))
                                 (deliver entered true)
                                 (when (= ::timed-out (wait-for release)) (throw (Exception. "test timeout"))))
                               {:observed (:call/id command)})))
        host (open! directory plugin)
        run (future (app/run-task! host "parent" "goal" {:limits {:max-model-requests 2}}))]
    (try
      (is (= true (wait-for entered)))
      (is (= :queued (:status (app/enqueue! host "parent" "change A" {:input-id "a"}))))
      (app/enqueue! host "parent" "follow up" {:input-id "later" :mode :follow-up :limits {:max-model-requests 1}})
      (app/enqueue! host "parent" "change B" {:input-id "b"})
      ;; Repeated submission is stable, but reusing the ID for different data fails.
      (app/enqueue! host "parent" "change A" {:input-id "a"})
      (is (= :store/event-conflict
             (:error/type (error-data #(app/enqueue! host "parent" "different" {:input-id "a"})))))
      (is (= ["a" "later" "b"] (mapv :input/id (app/pending-inputs host "parent"))))
      (deliver release true)
      (let [result (wait-for run) facts (store/events (:store host) "parent")
            starts (filter #(= :turn/start (:event/type %)) facts)
            claims (filter #(= :input/claimed (:event/type %)) facts)
            first-end (:event/seq (first (filter #(= :turn/end (:event/type %)) facts)))]
        (is (= :completed (:status result)))
        (is (= "done: follow up" (:reply result)))
        (is (= ["one" "two"] (mapv :id @observed)))
        (is (every? #(not-any? (fn [m] (#{"change A" "change B"} (:content m))) (:messages %)) @observed))
        (is (= ["change A" "change B"] (mapv :content (take-last 2 (:messages (second @requests))))))
        (is (= [:steer :steer :task] (mapv :delivery claims)))
        (is (= ["a" "b" "later"] (mapv :input/id claims)))
        (is (= 2 (count (distinct (map :task/id starts)))))
        (is (= 1 (get-in result [:state :model-requests])))
        (is (= (:state result) (agent/replay nil facts)))
        (is (empty? (app/pending-inputs host "parent")))
        (app/enqueue! host "parent" "stay on parent" {:input-id "parent-only"})
        (let [fork (app/fork! host "parent" "child" first-end)
              parent-at-boundary (agent/replay nil (filter #(<= (:event/seq %) first-end) facts))
              child (app/session-state host "child")]
          (is (= (:messages parent-at-boundary) (:messages child)))
          (is (empty? (:inbox child)))
          (is (nil? (:pending child)))
          (is (= 1 (count (store/events (:store host) "child"))))
          (is (= :completed (:status (app/run-task! host "child" "child goal"))))
          (is (= fork (app/fork! host "parent" "child" first-end)))
          (is (= :session/fork-boundary
                 (:error/type (error-data #(app/fork! host "parent" "bad" 1)))))
          (is (= 2 (count @observed)))))
      (finally (deliver release true) (wait-for run) (app/close! host)))))

(deftest cancellation-keeps-follow-ups-paused-across-reopen
  (let [directory (temp-dir) entered (promise) release (promise) calls (atom [])
        plugin (model-plugin (fn [{:keys [command]}]
                               (let [text (:content (last (:messages command)))]
                                 (swap! calls conj text)
                                 (when (= "wait" text) (deliver entered true) @release)
                                 {:type :final :content (str "done: " text)})))
        host (open! directory plugin)
        run (future (app/run-task! host "s" "wait"))]
    (try
      (is (= true (wait-for entered)))
      (app/enqueue! host "s" "next" {:input-id "next" :mode :follow-up})
      (is (:active? (app/cancel! host "s")))
      (let [result (wait-for run)]
        (is (= [:incomplete :cancelled] ((juxt :status :reason) result)))
        (is (= ["next"] (mapv :input/id (app/pending-inputs host "s")))))
      (is (= :paused (:status (app/pump! host "s"))))
      (is (= ["wait"] @calls))
      (finally (deliver release true) (wait-for run) (app/close! host)))
    (let [host (open! directory plugin)]
      (try
        (is (= :paused (:status (app/pump! host "s"))))
        (is (= "done: next" (:reply (app/resume! host "s"))))
        (is (= ["wait" "next"] @calls))
        (is (empty? (app/pending-inputs host "s")))
        (is (= :completed (:status (app/pump! host "s"))))
        (is (= ["wait" "next"] @calls))
        (finally (app/close! host))))))

(deftest queued-steering-survives-a-new-jvm-without-rewriting-the-interrupted-request
  (let [directory (temp-dir) host (fixture/open! directory) prepared (atom nil)]
    (try
      (is (= :test/pause
             (:error/type
              (error-data
               #(app/run-task! host "s" "original"
                               {:before-execute (fn [command]
                                                  (reset! prepared command)
                                                  (app/enqueue! host "s" "correction" {:input-id "steer"})
                                                  (app/enqueue! host "s" "next" {:input-id "next" :mode :follow-up})
                                                  (throw (ex-info "Stop after request" {:error/type :test/pause})))})))))
      (finally (app/close! host)))
    (let [result (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                                     "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                                     "clojure.main" "-m" "ca.jhuo.harness.session-fixture" (str directory)]
                                :timeout-ms 60000 :output-bytes 1048576})
          value (when (= 0 (:exit result)) (files/decode (:stdout result)))
          requests (vec (keep :command (:events value)))
          claims (filter #(= :input/claimed (:event/type %)) (:events value))]
      (is (= [:exited 0] ((juxt :status :exit) result)) (:stderr result))
      (is (= {:status :completed :reply "done: next"} (:first value) (:second value)))
      (is (= 4 (count requests)))
      (is (= [1 2 1 1] (mapv :attempt requests)))
      (is (= (:command/id @prepared) (:command/id (second requests))))
      (is (= (:messages @prepared) (:messages (second requests))))
      (is (= ["steer" "next"] (mapv :input/id claims)))
      (is (= 2 (count (distinct (map :task/id requests)))))
      (is (empty? (get-in value [:state :inbox]))))))

(defn- wait-until [f]
  (let [deadline (+ (System/currentTimeMillis) 20000)]
    (loop []
      (cond (f) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 10) (recur))))))

(deftest chat-reads-controls-while-the-model-is-waiting
  (let [directory (temp-dir) entered (promise) release (promise)
        cancelled (promise) finished (promise) settle-cancel (promise)
        plugin (model-plugin (fn [{:keys [command]}]
                               (let [text (:content (last (:messages command)))]
                                 (when (= "wait" text) (deliver entered true) @release)
                                 {:type :final :content (str "done: " text)})))
        host (open! directory plugin)
        input (PipedReader.) writer (PipedWriter. input) output (StringWriter.)
        send! (fn [line] (.write writer (str line "\n")) (.flush writer))
        chat (future
               (binding [*in* (BufferedReader. input) *out* output]
                 (cli/chat! host "s"
                            {:limits {:max-tool-calls-per-step 2}
                             :on-event (fn [event]
                                         (when (= :turn/end (:event/type event))
                                           (if (= :incomplete (:status event))
                                             (do (deliver cancelled true) (wait-for settle-cancel))
                                             (deliver finished true))))})))]
    (try
      (send! "wait")
      (is (= true (wait-for entered)))
      (send! "/queue next")
      (send! "/cancel")
      (is (= true (wait-for cancelled)))
      (is (= ["next"] (mapv :content (app/pending-inputs host "s"))))
      (send! "/resume")
      (send! "/pending")
      ;; The control reader has accepted resume while the previous execution
      ;; is still returning from its turn/end callback.
      (is (wait-until #(.contains (str output) ":content \"next\"")))
      (deliver settle-cancel true)
      (is (= true (wait-for finished)))
      (send! "/quit")
      (is (= :closed (:status (wait-for chat))))
      (is (.contains (str output) "done: next"))
      (is (empty? (app/pending-inputs host "s")))
      (is (= 2 (get-in (app/session-state host "s") [:limits :max-tool-calls-per-step])))
      (finally
        (deliver settle-cancel true)
        (deliver release true) (.close writer) (app/cancel! host "s")
        (wait-for chat) (app/close! host)))))

(deftest chat-cancel-and-close-do-not-run-an-earlier-queued-resume
  (doseq [stop ["/cancel" "/quit" nil]]
    (let [directory (temp-dir) entered (promise) release-model (promise)
          cancelled (promise) settle-cancel (promise) stopping (promise)
          calls (atom []) cancels (atom 0) cancel! app/cancel!
          plugin (model-plugin (fn [{:keys [command]}]
                                 (let [text (:content (last (:messages command)))]
                                   (swap! calls conj text)
                                   (when (= "wait" text) (deliver entered true) @release-model)
                                   {:type :final :content (str "done: " text)})))
          host (open! directory plugin)
          input (PipedReader.) writer (PipedWriter. input) output (StringWriter.)
          send! (fn [line] (.write writer (str line "\n")) (.flush writer))]
      (with-redefs [app/cancel! (fn [host session-id]
                                (let [result (cancel! host session-id)]
                                  (when (= 2 (swap! cancels inc)) (deliver stopping true))
                                  result))]
        (let [chat (future
                     (binding [*in* (BufferedReader. input) *out* output]
                       (cli/chat! host "s"
                                  {:on-event (fn [event]
                                               (when (and (= :turn/end (:event/type event))
                                                          (= :incomplete (:status event)))
                                                 (deliver cancelled true)
                                                 (wait-for settle-cancel)))})))]
          (try
            (send! "wait")
            (is (= true (wait-for entered)))
            (send! "/queue next")
            (send! "/cancel")
            (is (= true (wait-for cancelled)))
            (send! "/resume")
            (send! "/pending")
            (is (wait-until #(.contains (str output) ":content \"next\"")))
            (if stop (send! stop) (.close writer))
            (is (= true (wait-for stopping)))
            (when (= "/cancel" stop) (send! "/quit"))
            (is (not (realized? chat)) "Close must wait for the running callback to settle")
            (deliver settle-cancel true)
            (is (= :closed (:status (wait-for chat))))
            (is (= ["wait"] @calls) "Queued resume must not start work after cancel or close")
            (is (true? (:paused? (app/session-state host "s"))))
            (is (= ["next"] (mapv :content (app/pending-inputs host "s"))))
            (finally
              (deliver settle-cancel true) (deliver release-model true)
              (.close writer) (cancel! host "s")
              (wait-for chat) (app/close! host))))))))
