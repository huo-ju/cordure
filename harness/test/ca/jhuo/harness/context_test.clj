(ns ca.jhuo.harness.context-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.context :as context]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.support :refer [error-data]]
            [clojure.test :refer [deftest is]]))

(def options {:trigger-bytes 2048 :recent-bytes 512 :summary-bytes 512})
(defn- big [text] (apply str (repeat 120 text)))
(def history
  [{:role :user :content "Keep the original goal and constraints."}
   {:role :assistant :content "" :tool-calls [{:tool "read" :call/id "a" :arguments {}}
                                            {:tool "read" :call/id "b" :arguments {}}]}
   {:role :tool :call/id "a" :content (big "observed A.")}
   {:role :tool :call/id "b" :content (big "observed B.")}
   {:role :assistant :content "Both files were inspected."}
   {:role :user :content "Continue from the actual results."}])

(deftest summaries-preserve-complete-tool-groups-and-current-task-input
  (let [command {:command/type :model/request :model :test :system "rules" :tools {"read" {}}
                 :messages history :context/task-start 0}
        request (context/prepare options command)
        summary (context/accept-summary request {:type :final :content "Two files inspected; continue implementation."})
        next (context/prepare options (assoc command :context/summary summary))]
    (is (= :context/summary (:purpose request)))
    (is (= {} (:tools request)))
    (is (<= 4 (:covered summary)))
    (is (not= 2 (:covered summary)))
    (is (not= 3 (:covered summary)))
    (is (= (first history) (second (:messages next))))
    (is (= (last history) (last (:messages next))))
    (is (nil? (:purpose next)))
    (is (< (context/data-bytes (:messages next)) (context/data-bytes history)))
    (is (= history (:messages command)))
    (is (= :context/summary-invalid
           (:error/type (error-data #(context/accept-summary request {:type :final :content (big "too long")})))))
    (is (= :context/summary-invalid
           (:error/type (error-data #(context/accept-summary request {:type :tool-calls :calls []})))))))

(deftest compaction-rejects-orphaned-results-and-invalid-byte-policies
  (is (= :context/message-shape
         (:error/type (error-data #(context/groups [{:role :tool :call/id "x"}] 0)))))
  (is (= :context/message-shape
         (:error/type (error-data #(context/groups (subvec history 0 3) 0)))))
  (is (= :context/config (:error/type (error-data #(context/configure! {:recent-bytes 131072})))))
  (is (= :context/config (:error/type (error-data #(context/configure! {:unknown 4}))))))

(deftest large-recent-results-do-not-resummarize-a-tiny-prefix-or-the-current-goal
  (let [messages [{:role :user :content (big "old background ")}
                  {:role :assistant :content "ACK"}
                  {:role :user :content "Keep this current goal."}
                  {:role :assistant :content "" :tool-calls [{:tool "read" :call/id "recent" :arguments {}}]}
                  {:role :tool :call/id "recent" :content (big "large recent observation ")}]
        command {:command/type :model/request :model :test :messages messages :tools {}
                 :context/summary {:covered 1 :text "Earlier facts remain available."}
                 :context/task-start 2}
        prepared (context/prepare options command)]
    (is (nil? (:purpose prepared)))
    (is (= 1 (get-in prepared [:context/selection :covered])))
    (is (= (last messages) (last (:messages prepared))))
    (let [goal-only {:command/type :model/request :model :test :tools {}
                     :messages [{:role :user :content (big "large current goal ")}
                                {:role :assistant :content "Continue."}]
                     :context/task-start 0}]
      (is (nil? (:purpose (context/prepare options goal-only)))))))

(deftest recorded-summary-continues-the-task-and-replay-never-calls-the-model
  (let [calls (atom [])
        model (fn [{:keys [command]}]
                (swap! calls conj command)
                {:type :final :content (if (= :context/summary (:purpose command)) "Historical facts summarized." "Finished.")})
        model-plugin {:plugin/id :test/model :program seed/empty-program :handlers {}
                      :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/model}}}}
                      :adapters {:test/model model}}
        bundle (runtime/prepare-harness seed/host (seed/catalog [(context/plugin options) model-plugin]))
        state (assoc agent/initial-state :messages history)
        result (driver/run-turn! bundle state {:event/type :user/message :content "A new goal must stay visible."})
        replayed (agent/replay nil state (:events result))]
    (is (= :completed (:status result)))
    (is (= "Finished." (:reply result)))
    (is (= [:context/summary nil] (mapv :purpose @calls)))
    (is (= 2 (get-in result [:state :model-requests])))
    (is (= (:state result) replayed))
    (is (= "Historical facts summarized." (get-in replayed [:context/summary :text])))
    (is (= "A new goal must stay visible." (get-in (second @calls) [:messages (dec (count (:messages (second @calls)))) :content])))
    (is (= (+ 2 (count history)) (count (:messages replayed))))
    (let [command (first @calls)
          requested (protocol/requested-event (assoc command :attempt 2 :request/id (str (:command/id command) "/2")))]
      (is (= (:context/selection command) (get-in requested [:command :context/selection]))))))

(deftest summary-failure-and-task-budget-do-not-drop-history-or-execute-summary-tools
  (doseq [budget? [true false]]
    (let [calls (atom 0)
          model-plugin {:plugin/id :test/model :program seed/empty-program :handlers {}
                        :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/model}}}}
                        :adapters {:test/model (fn [_]
                                                (swap! calls inc)
                                                (if budget? {:type :final :content "Historical work."}
                                                    {:type :tool-calls
                                                     :calls [{:tool "must_not_execute" :call/id "forbidden" :arguments {}}]
                                                     :provider/metadata {:usage {:total_tokens 7}}}))}}
          bundle (runtime/prepare-harness seed/host (seed/catalog [(context/plugin options) model-plugin]))
          result (driver/run-turn! bundle (assoc agent/initial-state :messages history)
                                   {:event/type :user/message :content "Keep going."}
                                   {:limits {:max-model-requests 1}})]
      (is (= 1 @calls))
      (is (= (conj history {:role :user :content "Keep going."}) (get-in result [:state :messages])))
      (is (empty? (filter #(= :tool/requested (:event/type %)) (:events result))))
      (if budget?
        (do (is (= [:incomplete :model-budget] ((juxt :status :reason) result)))
            (is (map? (get-in result [:state :context/summary]))))
        (do (is (= :failed (:status result)))
            (is (= :context/summary-invalid (get-in result [:state :failure :code])))
            (is (= 7 (get-in result [:state :failure :details :provider/metadata :usage :total_tokens])))
            (is (= "must_not_execute"
                   (get-in (first (filter #(= :model/failed (:event/type %)) (:events result)))
                           [:rejected-response :calls 0 :tool])))
            (is (nil? (get-in result [:state :context/summary]))))))))
