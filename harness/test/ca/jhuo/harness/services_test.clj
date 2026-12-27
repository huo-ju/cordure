(ns ca.jhuo.harness.services-test
  (:require [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.service-receipts :as receipts]
            [ca.jhuo.harness.services :as services]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [error-data temp-dir]]
            [clojure.test :refer [deftest is]])
  (:import [java.util.concurrent CompletableFuture]))

(defn- wait-for [result]
  (let [value (deref result 5000 ::timeout)]
    (when (= ::timeout value) (throw (ex-info "Lifecycle barrier timed out" {})))
    value))

(defn- wait-until [f]
  (let [deadline (+ (System/nanoTime) 5000000000)]
    (loop []
      (when-not (f)
        (when (> (System/nanoTime) deadline) (throw (ex-info "Lifecycle condition timed out" {})))
        (Thread/yield)
        (recur)))))

(defn- declaration
  ([id] {:id id :type id :spec {}})
  ([id dependencies] (assoc (declaration id) :dependencies dependencies)))

(defn- factory [open!]
  {:build-id "service-lifetime-fixture-v1" :configure! identity :open! open!})

(defn- handle [close!]
  {:info {} :tools [] :alive? (constantly true) :invoke! (fn [_ _ _]) :close! close!})

(defn- options [declarations grants]
  {:declarations declarations :grants (into {} (map (fn [[id tools]] [id {:tools tools}])) grants)})

(defn- error-type [f] (:error/type (error-data f)))

(defn- manage! [runtime action id request]
  (services/manage! runtime action id request "owner" {} false))

(def tools
  [{:name "lookup"
    :inputSchema {:type "object" :properties {:id {:type "integer"}}
                  :required ["id"] :additionalProperties false}}
   {:name "private" :inputSchema {:type "object"}}])

(defn- provider [serial start-count events]
  (factory
   (fn [_ _]
     (swap! start-count inc)
     (let [version (swap! serial inc) alive? (atom true)]
       {:info {:version version} :tools tools :alive? #(deref alive?)
        :invoke! (fn [tool args _]
                   (when-not @alive? (throw (ex-info "Provider already closed" {})))
                   {:version version :tool tool :arguments args})
        :close! #(do (reset! alive? false) (swap! events conj [:provider version]))}))))

(deftest dependency-declarations-require-exact-grants-and-reject-cycles
  (let [types (zipmap ["provider" "consumer"] (repeat (factory (fn [_ _] (handle (constantly nil))))))
        provider (declaration "provider")
        declare #(services/configure! (options % {"provider" ["lookup"] "consumer" []}) types)]
    (is (= {"provider" ["lookup"]}
           (get-in (declare [provider (declaration "consumer" {"provider" ["lookup"]})])
                   [:declarations 1 :dependencies])))
    (is (= :service/dependency (error-type #(declare [provider (declaration "consumer" {"provider" ["private"]})]))))
    (is (= :service/dependency (error-type #(declare [provider (declaration "consumer" {"missing" []})]))))
    (is (= :service/dependency-cycle
           (error-type #(declare [(declaration "provider" {"consumer" []}) (declaration "consumer" {"provider" []})]))))))

(deftest retired-provider-remains-bound-to-old-generation-through-concurrent-cleanups
  (let [serial (atom 0) events (atom []) starts (atom 0) capabilities (atom {})
        first-disposing (promise) second-disposing (promise)
        release-first (promise) release-second (promise)
        first-complete (CompletableFuture.)
        consumer (fn [id disposing close!]
                   (factory
                    (fn [_ {:keys [dependencies]}]
                      (let [cap (get dependencies "provider")]
                        (swap! capabilities update id (fnil conj []) cap)
                        (handle #(do (deliver disposing true) (close! (:invoke! cap))))))))
        declarations [(declaration "provider")
                      (declaration "first" {"provider" ["lookup"]})
                      (declaration "second" {"provider" ["lookup"]})
                      (declaration "late" {"provider" ["lookup"]})]
        types {"provider" (provider serial starts events)
               "first" (consumer "first" first-disposing
                                 (fn [call!]
                                   (future
                                     (try
                                       (wait-for release-first)
                                       (swap! events conj [:first (:version (call! "lookup" {:id 1}))])
                                       (.complete first-complete true)
                                       (catch Throwable e (.completeExceptionally first-complete e))))
                                   first-complete))
               "second" (consumer "second" second-disposing
                                  (fn [call!]
                                    (future (wait-for release-second)
                                            (swap! events conj [:second (:version (call! "lookup" {:id 2}))]))))
               "late" (factory (fn [_ {:keys [dependencies]}]
                                   (swap! capabilities assoc "late" [(get dependencies "provider")])
                                   (handle (constantly nil))))}
        config (services/configure!
                (options declarations {"provider" ["lookup" "private"] "first" [] "second" [] "late" []}) types)]
    (with-open [s (store/open! (temp-dir))]
      (let [runtime (services/open! s config types)]
        (try
          (is (= :service/dependency-unavailable (error-type #(services/start! runtime "first" {}))))
          (let [original (:result (manage! runtime "start" "provider" "start-provider"))
                generation (:generation original)]
            (is (= "completed" (:status (manage! runtime "start" "first" "start-first"))))
            (is (= "completed" (:status (manage! runtime "start" "second" "start-second"))))
            (let [{bound-generation :generation call! :invoke!} (first (get @capabilities "first"))
                  stop (future (manage! runtime "stop" "provider" "stop-old-provider"))]
              (wait-for first-disposing)
              (wait-for second-disposing)
              (is (= generation bound-generation))
              (is (not (realized? stop)))
              (is (empty? @events))
              (is (= :service/dependency-unavailable (error-type #(services/start! runtime "late" {}))))
              (is (= :service/not-running
                     (error-type #(services/invoke! runtime "provider" "lookup" {:id 0} "after-retire" "owner" {} false))))
              (is (= :service/denied (error-type #(call! "private" {}))))
              (is (= :service/schema-invalid (error-type #(call! "lookup" {}))))
              (let [replacement (services/start! runtime "provider" {})
                    new-generation (:generation replacement)]
                (is (not= generation new-generation))
                (services/start! runtime "late" {})
                (is (= 2 (:version ((get-in @capabilities ["late" 0 :invoke!]) "lookup" {:id 3}))))
                (is (= 1 (:version (call! "lookup" {:id 4}))))
                (let [rows (store/query s "SELECT key,data FROM meta WHERE key LIKE 'platform.service%'" [])
                      recovered (atom [])]
                  (with-open [crashed (store/open! (temp-dir))]
                    (doseq [{:keys [key data]} rows] (store/set-meta! crashed key (files/decode data)))
                    (with-redefs [containment/ensure-stopped! (fn [unit _] (swap! recovered conj unit))]
                      (let [reopened (services/open! crashed config types)]
                        (is (every? (set @recovered) [(:unit original) (:unit replacement)]))
                        (is (= "interrupted" (:status (services/status reopened "provider"))))
                        (is (= 2 @starts))
                        (services/close! reopened)))))
                (deliver release-first true)
                (.get first-complete 5 java.util.concurrent.TimeUnit/SECONDS)
                (is (= [[:first 1]] @events))
                (is (not (realized? stop)))
                (deliver release-second true)
                (let [receipt (wait-for stop)]
                  (is (= "completed" (:status receipt)))
                  (is (= generation (get-in receipt [:result :generation]))))
                (is (= [[:first 1] [:second 1] [:provider 1]] @events))
                (is (= :service/dependency-retired (error-type #(call! "lookup" {:id 5}))))
                (is (= new-generation (:generation (services/status runtime "provider"))))
                (is (= "running" (:status (services/status runtime "provider")))))))
          (finally
            (deliver release-first true)
            (deliver release-second true)
            (services/close! runtime)))))))

(deftest provider-stop-waits-for-opening-dependent-and-rollback-cleanup
  (let [opening (promise) open-release (promise) cleaning (promise) cleanup-release (promise)
        events (atom [])
        types {"provider" (provider (atom 0) (atom 0) events)
               "consumer" (factory
                           (fn [_ {:keys [dependencies]}]
                             (deliver opening true)
                             (wait-for open-release)
                             (let [call! (get-in dependencies ["provider" :invoke!])]
                               (handle #(do (deliver cleaning true)
                                            (wait-for cleanup-release)
                                            (swap! events conj [:rollback (:version (call! "lookup" {:id 9}))]))))))}
        config (services/configure!
                (options [(declaration "provider") (declaration "consumer" {"provider" ["lookup"]})]
                         {"provider" ["lookup"] "consumer" []}) types)]
    (with-open [s (store/open! (temp-dir))]
      (with-redefs [containment/ensure-stopped! (fn [_ _] true)]
        (let [runtime (services/open! s config types)]
          (try
            (services/start! runtime "provider" {})
            (let [start (future (error-type #(services/start! runtime "consumer" {})))]
              (wait-for opening)
              (let [stop (future (services/stop! runtime "provider"))]
                ;; The in-progress factory still holds the provider until its rollback can finish.
                (wait-until #(= "stopping" (:status (services/status runtime "provider"))))
                (is (empty? @events))
                (deliver open-release true)
                (wait-for cleaning)
                (is (not (realized? stop)))
                (is (not (realized? start)))
                (deliver cleanup-release true)
                (is (= :task/cancelled (wait-for start)))
                (is (= "stopped" (:status (wait-for stop))))
                (is (= [[:rollback 1] [:provider 1]] @events))))
            (finally
              (deliver open-release true)
              (deliver cleanup-release true)
              (services/close! runtime))))))))

(deftest concurrent-start-returns-the-generation-it-joined
  (let [first-opening (promise) release-open (promise)
        join-thread (promise) returning (promise) release-return (promise)
        starts (atom 0) checks (atom 0) initial-context (promise)
        types {"provider" (factory
                           (fn [_ {:keys [context]}]
                             (when (= 1 (swap! starts inc))
                               (deliver initial-context context)
                               (deliver first-opening true)
                               (wait-for release-open))
                             (handle (constantly nil))))}
        config (services/configure! (options [(declaration "provider")] {"provider" []}) types)]
    (with-open [s (store/open! (temp-dir))]
      (let [runtime (services/open! s config types)]
        (try
          (let [first-start (future (services/start! runtime "provider" {}))]
            (wait-for first-opening)
            (let [joined (future
                           (deliver join-thread (Thread/currentThread))
                           (services/start! runtime "provider"
                                            {:cancelled? (fn []
                                                           (when (= 2 (swap! checks inc))
                                                             (deliver returning true)
                                                             (wait-for release-return))
                                                           false)}))
                  ^Thread join-thread (wait-for join-thread)]
              (wait-until #(= java.lang.Thread$State/WAITING (.getState join-thread)))
              (deliver release-open true)
              (let [original (wait-for first-start)
                    cancelled? (:cancelled? (wait-for initial-context))]
                (wait-for returning)
                (is (false? (cancelled?)))
                (services/stop! runtime "provider")
                (let [replacement (services/start! runtime "provider" {})]
                  (is (true? (cancelled?)))
                  (is (= 2 @starts))
                  (is (not= (:generation original) (:generation replacement)))
                  (deliver release-return true)
                  (is (= original (wait-for joined)))))))
          (finally
            (deliver release-open true)
            (deliver release-return true)
            (services/close! runtime)))))))

(deftest cleanup-error-releases-transitive-providers-and-is-reported-to-the-manager
  (let [events (atom [])
        types {"provider" (provider (atom 0) (atom 0) events)
               "middle" (factory
                         (fn [_ {:keys [dependencies]}]
                           (handle #(swap! events conj [:middle
                                                        (:version ((get-in dependencies ["provider" :invoke!]) "lookup" {:id 1}))]))))
               "leaf" (factory
                       (fn [_ _]
                         (handle #(do (swap! events conj [:leaf])
                                      (CompletableFuture/failedFuture
                                       (ex-info "Cleanup failed" {:error/type :fixture/cleanup}))))))}
        config (services/configure!
                (options [(declaration "provider") (declaration "middle" {"provider" ["lookup"]})
                          (declaration "leaf" {"middle" []})]
                         {"provider" ["lookup"] "middle" [] "leaf" []}) types)]
    (with-open [s (store/open! (temp-dir))]
      (let [runtime (services/open! s config types)]
        (try
          (doseq [id ["provider" "middle" "leaf"]] (services/start! runtime id {}))
          (let [result (manage! runtime "stop" "provider" "stop")]
            (is (= "unknown" (:status result)))
            (is (= :fixture/cleanup (:reason result))))
          (is (= [[:leaf] [:middle 1] [:provider 1]] @events))
          (is (= ["stopped" "stopped" "failed"] (mapv :status (services/list-services runtime))))
          (is (true? (:cleanup-pending (services/status runtime "leaf"))))
          (finally (services/close! runtime)))))))

(deftest concurrent-host-close-drains-cancelled-call-receipts-once
  (let [invoking (promise) closing (promise) release-call (promise) closes (atom 0)
        types {"provider" (factory
                           (fn [_ _]
                             (assoc (handle #(do (swap! closes inc) (deliver closing true))) :tools tools
                                    :invoke! (fn [_ _ {:keys [cancelled?]}]
                                               (deliver invoking true)
                                               (wait-for release-call)
                                               (when (cancelled?)
                                                 (throw (ex-info "Call cancelled" {:error/type :task/cancelled})))))))}
        config (services/configure! (options [(declaration "provider")] {"provider" ["lookup"]}) types)]
    (with-open [s (store/open! (temp-dir))]
      (let [runtime (services/open! s config types)]
        (try
          (services/start! runtime "provider" {})
          (let [call (future (services/invoke! runtime "provider" "lookup" {:id 1} "call" "owner" {} false))]
            (wait-for invoking)
            (let [first-close (future (services/close! runtime))]
              (wait-for closing)
              (let [second-close (future (services/close! runtime))]
                (is (= "running" (:status (receipts/get-receipt s "call" "owner"))))
                (is (= :service/closed (error-type #(services/start! runtime "provider" {}))))
                (is (not (realized? first-close)))
                (is (not (realized? second-close)))
                (deliver release-call true)
                (is (= :task/cancelled (:reason (wait-for call))))
                (wait-for first-close)
                (wait-for second-close)
                (is (= "unknown" (:status (receipts/get-receipt s "call" "owner"))))
                (is (= 1 @closes)))))
          (finally
            (deliver release-call true)
            (services/close! runtime)))))))

(deftest managed-cleanup-errors-settle-durable-receipts-before-close
  (doseq [async? [false true]]
    (let [directory (temp-dir)
          failed (AssertionError. "Cleanup failed")
          cleanup-count (atom 0)
          settlement-started (promise) write-receipt (promise)
          set-meta! store/set-meta!
          types {"service" (factory
                            (fn [_ _]
                              (handle #(do (swap! cleanup-count inc)
                                           (if async?
                                             (CompletableFuture/failedFuture failed)
                                             (throw failed))))))}
          config (services/configure! (options [(declaration "service")] {"service" []}) types)]
      (with-open [s (store/open! directory)]
        (let [runtime (services/open! s config types)]
          (try
            (services/start! runtime "service" {})
            (with-redefs [store/set-meta! (fn [s key value]
                                          (when (and (= "stop-error" (:receipt/id value))
                                                     (= "unknown" (:status value)))
                                            (deliver settlement-started true)
                                            (wait-for write-receipt))
                                          (set-meta! s key value))]
              (let [stop (future
                           (try (manage! runtime "stop" "service" "stop-error")
                                (catch AssertionError failure failure)))]
                (wait-for settlement-started)
                (let [close (future (services/close! runtime))]
                  (wait-until #(not (:open? @(:lifecycle runtime))))
                  (is (not (realized? close)))
                  (is (= "running" (:status (receipts/get-receipt s "stop-error" "owner"))))
                  (deliver write-receipt true)
                  (is (identical? failed (wait-for stop)))
                  (wait-for close)
                  (is (= 1 @cleanup-count)))))
            (finally
              (deliver write-receipt true)
              (services/close! runtime)))))
      (with-open [s (store/open! directory)]
        (let [receipt (receipts/get-receipt s "stop-error" "owner")]
          (is (= "unknown" (:status receipt)))
          (is (= :service/failed (:reason receipt)))
          (is (integer? (:finished-at receipt))))))))
