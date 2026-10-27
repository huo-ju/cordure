(ns ca.jhuo.harness.context-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.context :as context]
            [ca.jhuo.harness.chat-completions :as chat]
            [ca.jhuo.harness.deepseek-test :refer [with-server respond]]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.openai-compatible :as compatible]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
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

(deftest summaries-exclude-provider-reasoning-without-changing-ordinary-history
  (let [reasoning (big "Provider scratch work stays in the original facts. ")
        messages [{:role :user :content "Keep the actual goal."}
                  {:role :assistant :content "Inspect the file."
                   :reasoning-content reasoning :reasoning {:opaque reasoning}
                   :tool-calls [{:tool "read" :call/id "observed" :arguments {:path "input.txt"}}]}
                  {:role :tool :tool "read" :call/id "observed" :content {:value "verified content"}}
                  {:role :user :content "Continue from the observation."}]
        command {:command/type :model/request :model :test :tools {} :messages messages :context/task-start 0}
        request (context/prepare options command)
        transcript (schema/read-json (:transcript-fragment (schema/read-json (get-in request [:messages 0 :content]))))
        recent (context/prepare options (assoc command :messages (subvec messages 0 3)))]
    (is (= :context/summary (:purpose request)))
    (is (false? (get-in request [:context/selection :more?])))
    (is (= (schema/json-value [(dissoc (second messages) :reasoning-content :reasoning) (nth messages 2)])
           (schema/json-value (:messages transcript))))
    (is (= messages (:messages command)))
    (is (nil? (:purpose recent)))
    (is (= (subvec messages 0 3) (:messages recent)))
    (is (= reasoning (get-in recent [:messages 1 :reasoning-content])))
    (is (= {:opaque reasoning} (get-in recent [:messages 1 :reasoning])))))

(deftest oversized-summary-repairs-once-without-advancing-or-dropping-history
  (doseq [repair-succeeds? [true false]]
    (let [calls (atom []) summaries (atom 0) oversized (apply str (repeat 600 "x"))
          old-summary {:covered 1 :text "Earlier verified facts."}
          model-plugin
          {:plugin/id :test/summary-repair :program seed/empty-program :handlers {}
           :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/summary-repair}}}}
           :adapters {:test/summary-repair
                      (fn [{:keys [command]}]
                        (swap! calls conj command)
                        (let [n (when (= :context/summary (:purpose command)) (swap! summaries inc))]
                          {:type :final
                           :content (cond (or (= n 2) (and (= n 3) (not repair-succeeds?))) oversized
                                          n "Verified facts retained."
                                          :else "Finished.")
                           :provider/metadata {:usage {:total_tokens (or n 1)}}}))}}
          bundle (runtime/prepare-harness seed/host
                                          (seed/catalog [(context/plugin (assoc options :summary-input-bytes 512)) model-plugin]))
          before (assoc agent/initial-state :messages history :context/summary old-summary)
          result (driver/run-turn! bundle before {:event/type :user/message :content "Keep this new goal."}
                                   {:limits {:max-model-requests nil}})
          failures (filterv #(= :model/failed (:event/type %)) (:events result))
          projected (rest (reductions agent/apply-event before (:events result)))
          rejected (first (keep (fn [[event state]] (when (= :model/failed (:event/type event)) state))
                                (map vector (:events result) projected)))
          original (nth @calls 1) retry (nth @calls 2)]
      (is (= (if repair-succeeds? :completed :failed) (:status result)))
      (is (= (if repair-succeeds? 1 2) (count failures)))
      (is (= 2 (get-in (first failures) [:error :details :provider/metadata :usage :total_tokens])))
      (is (= oversized (get-in (first failures) [:rejected-response :content])))
      (is (= (:messages original) (:messages retry)))
      (is (= (:context/selection original) (:context/selection retry)))
      (is (= 512 (get-in retry [:context/selection :summary-max-bytes])))
      (is (.contains (:system retry) "600 UTF-8 bytes"))
      (is (= old-summary (:context/summary rejected)))
      (is (= 512 (get-in rejected [:context/work :offset])))
      (is (= history (subvec (get-in result [:state :messages]) 0 (count history))))
      (is (= (:state result) (agent/replay nil before (:events result))))
      (is (= (count @calls) (get-in result [:state :model-requests])))
      (if repair-succeeds?
        (do (is (nil? (get-in result [:state :context/work])))
            (is (nil? (get-in result [:state :context/summary-retry]))))
        (do (is (= 3 @summaries))
            (is (= old-summary (get-in result [:state :context/summary])))
            (is (= 512 (get-in result [:state :context/work :offset]))))))))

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

(deftest fragment-progress-keeps-the-last-complete-summary-and-all-user-corrections
  (let [calls (atom [])
        messages (assoc-in history [2 :content] (apply str (repeat 300 "😀结果")))
        old-summary {:covered 1 :text "Original constraints retained."}
        model-plugin {:plugin/id :test/model :program seed/empty-program :handlers {}
                      :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/model}}}}
                      :adapters {:test/model (fn [{:keys [command]}]
                                              (swap! calls conj command)
                                              {:type :final :content "Verified facts retained."})}}
        bundle (runtime/prepare-harness seed/host
                                        (seed/catalog [(context/plugin (assoc options :summary-input-bytes 512)) model-plugin]))
        before (assoc agent/initial-state :messages messages :context/summary old-summary)
        result (driver/run-turn! bundle before {:event/type :user/message :content "Keep this task."}
                                 {:limits {:max-model-requests nil}})
        fragments (filterv #(= :context/summary (:purpose %)) @calls)
        projected (rest (reductions agent/apply-event before (:events result)))
        working (filter :context/work projected)]
    (is (= :completed (:status result)))
    (is (> (count fragments) 3))
    (is (seq working))
    (is (every? #(= old-summary (:context/summary %)) working))
    (is (nil? (get-in result [:state :context/work])))
    (is (every? #(<= (alength (files/utf8 (:transcript-fragment (schema/read-json (get-in % [:messages 0 :content]))))) 512)
                fragments))
    (is (= (schema/json-value (subvec messages 1 (get-in (last fragments) [:context/selection :summarize-through])))
           (schema/json-value
            (get (schema/read-json
                  (apply str (map #(:transcript-fragment (schema/read-json (get-in % [:messages 0 :content]))) fragments)))
                 :messages))))
    (is (= (:state result) (agent/replay nil before (:events result))))
    (let [command {:command/type :model/request :model :test :tools {} :messages messages :context/task-start 0
                   :context/force-compaction true}
          prepared (context/prepare options command)
          summary (context/accept-summary prepared {:type :final :content "Both files inspected."})
          next (context/prepare options (assoc command :context/force-compaction false :context/summary summary))]
      (is (= (filterv #(= :user (:role %)) messages)
             (vec (rest (:messages next))))))))

(deftest real-http-overflow-compacts-and-retries-the-ordinary-request-once
  (doseq [retry-overflows? [false true]]
    (let [ordinary (atom 0) fragment-sizes (atom []) requests (atom [])]
      (with-server
        (fn [exchange]
          (let [body (schema/read-json (slurp (.getRequestBody exchange)))
                summary? (.startsWith (get-in body [:messages 0 :content]) "Summarize historical")
                fragment (when summary? (:transcript-fragment (schema/read-json (get-in body [:messages 1 :content]))))]
            (swap! requests conj body)
            (when summary? (swap! fragment-sizes conj (alength (files/utf8 fragment))))
            (if (if summary? (> (alength (files/utf8 fragment)) 256)
                    (or (= 1 (swap! ordinary inc)) retry-overflows?))
              (respond exchange 400 {:error {:code "context_length_exceeded" :message "Provider detail stays private."}})
              (respond exchange 200 {:choices [{:finish_reason "stop"
                                                :message {:content (if summary? "Observed facts." "Recovered.")}}]}))))
        (fn [url]
          (let [model (compatible/plugin {:model "fixture" :base-url url :allow-http? true})
                bundle (runtime/prepare-harness
                        seed/host (seed/catalog [model (context/plugin (assoc options :trigger-bytes 131072 :summary-input-bytes 512))]))
                result (driver/run-turn! bundle (assoc agent/initial-state :messages history)
                                         {:event/type :user/message :content "Current goal stays intact."}
                                         {:limits {:max-model-requests nil}})
                failed (filter #(= :model/failed (:event/type %)) (:events result))]
            (is (= (if retry-overflows? :failed :completed) (:status result)))
            (is (= 2 @ordinary))
            (is (= 512 (first @fragment-sizes)))
            (is (every? #(<= % 256) (rest @fragment-sizes)))
            (is (<= 2 (count failed)))
            (is (every? #(= :model/context-overflow (get-in % [:error :code])) failed))
            (is (= "Current goal stays intact." (:content (last (:messages (last @requests))))))
            (is (not (.contains (pr-str (:events result)) "Provider detail stays private.")))
            (is (= (:state result) (agent/replay nil (assoc agent/initial-state :messages history) (:events result))))))))))

(deftest overflow-classification-and-no-reducible-history-stop-clearly
  (doseq [[status body code]
          [[400 "{\"error\":{\"code\":\"context_length_exceeded\"}}" :model/context-overflow]
           [400 "{\"error\":{\"message\":\"Maximum context length is 1000 tokens. However, you requested 2000 tokens.\"}}" :model/context-overflow]
           [400 "{\"error\":{\"message\":\"maximum context length setting must be a positive integer\"}}" :model/http]
           [400 "{\"error\":{\"message\":\"Missing reasoning_content\"}}" :model/http]
           [413 "{}" :model/http]
           [500 "{\"error\":{\"code\":\"context_length_exceeded\"}}" :model/http]]]
    (is (= code (:error/type (chat/http-error status body)))))
  (let [calls (atom 0)
        plugin {:plugin/id :test/overflow :program seed/empty-program :handlers {}
                :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/overflow}}}}
                :adapters {:test/overflow (fn [_] (swap! calls inc)
                                           (throw (ex-info "Full" {:error/type :model/context-overflow})))}}
        bundle (runtime/prepare-harness seed/host (seed/catalog [plugin (context/plugin options)]))
        result (driver/run-turn! bundle agent/initial-state {:event/type :user/message :content (big "large goal ")})]
    (is (= 1 @calls))
    (is (= :failed (:status result)))
    (is (= :context/unrecoverable (get-in result [:state :failure :code])))
    (is (= 1 (count (get-in result [:state :messages]))))))
