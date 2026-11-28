(ns ca.jhuo.harness.uninstall-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.pure-tool-fixture :as fixture]
            [ca.jhuo.harness.pure-tool-test :refer [tool-manifest tool-source]]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is testing]])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- operate! [host session arguments]
  (let [result (app/operate! host session arguments)]
    (is (= :completed (:status result)) (pr-str (:result result)))
    (is (zero? (get-in result [:state :model-requests])))
    (:result result)))

(defn- candidate! [host label manifest]
  (let [saved (operate! host (str label "-save") {:action "save_package" :manifest manifest :source tool-source})
        validation (operate! host (str label "-validate")
                             {:action "validate_package" :package-id (:package-id saved)
                              :expected-revision (:revision (manager/capture! host))})]
    (is (= :accept (:decision validation)))
    {:action "install_package" :package-id (:package-id saved) :evaluation-id (:id validation)
     :expected-revision (:revision (manager/capture! host))}))

(def input {:values [2 3] :tag "kept" :enabled false})

(deftest removal-preserves-pinned-tools-and-protects-required-capabilities
  (let [directory (temp-dir) host (fixture/open! directory)
        started (CountDownLatch. 1) release (CountDownLatch. 1)]
    (try
      (let [one (candidate! host "sum" tool-manifest)]
        (operate! host "install-sum" one)
        (operate! host "install-keep"
                  (candidate! host "keep" (assoc tool-manifest :plugin-id "tool/keep" :tool-name "keep_sum")))
        (let [arguments {:action "uninstall" :plugin-id "tool/sum" :expected-revision 2}
              before (store/active-installation (:store host))
              pinned (future (app/invoke-tool!
                              host "pinned" "sum_values" input
                              {:before-execute (fn [command]
                                                 (when (= "sum_values" (:tool command))
                                                   (.countDown started)
                                                   (when-not (.await release 60 TimeUnit/SECONDS)
                                                     (throw (ex-info "Pinned invocation timed out" {})))))}))]
          (try
            (is (.await started 30 TimeUnit/SECONDS))
            (doseq [requirements [{"sum_values" []} {"sum_values" ["required"]} ["direct"]]]
              (let [refused (app/operate! host (str "guard-" (hash requirements)) arguments
                                          {:required-capabilities requirements})]
                (is (= :activation/task-capabilities (get-in refused [:result :error :code])))
                (is (= before (store/active-installation (:store host))))))
            (is (= :uninstall/plugin-missing
                   (get-in (app/operate! host "seed" (assoc arguments :plugin-id "seed/management"))
                           [:result :error :code])))
            (let [removed (app/operate! host "remove" arguments {:required-capabilities {"keep_sum" []}})]
              (is (= :completed (:status removed)))
              (is (= "tool/sum" (get-in removed [:result :plugin-id])))
              (is (= (:package-id one) (get-in removed [:result :removed-package-id])))
              (is (= 3 (get-in removed [:result :revision])))
              (is (= 2 (count (:turns removed)))))
            (is (= ["tool/keep"] (mapv :plugin-id (:packages (store/active-installation (:store host))))))
            (is (nil? (get-in (manager/capture! host) [:runtime :root :harness/tools "sum_values"])))
            (is (= :uninstall (get-in (store/active-installation (:store host)) [:reason])))
            (is (= (:package-id one) (:package-id (packages/verify! (:store host) (:package-id one) (get-in host [:worker :id])))))
            (is (= :activation/stale-base
                   (get-in (app/operate! host "stale-remove" arguments) [:result :error :code])))
            (finally (.countDown release)))
          (let [result (deref pinned 30000 ::timeout)]
            (is (= :completed (:status result)))
            (is (= {:total 5 :tag "kept" :enabled false} (:result result)))
            (is (= 2 (get-in result [:state :revision]))))
          (is (= :failed (:status (app/invoke-tool! host "new-turn" "sum_values" input)))))
        ;; A removed package remains available, but its old installation approval
        ;; cannot be reused against the new base revision.
        (is (= :activation/evaluation-mismatch
               (get-in (app/operate! host "stale-evaluation" (assoc one :expected-revision 3)) [:result :error :code])))
        (let [check (operate! host "revalidate" {:action "validate_package" :package-id (:package-id one)
                                                 :expected-revision 3})]
          (operate! host "reinstall" (assoc one :expected-revision 3 :evaluation-id (:id check))))
        (is (= 4 (:revision (manager/capture! host))))
        (is (= 2 (count (store/records (:store host) :packages)))))
      (finally (.countDown release) (app/close! host)))
    (let [host (fixture/open! directory)]
      (try
        (is (= 5 (get-in (fixture/invoke! host "reopened" "sum_values" input) [:value :total])))
        (is (= 4 (:revision (manager/capture! host))))
        (finally (app/close! host))))))

(defn- child! [directory mode]
  (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java") "--enable-native-access=ALL-UNNAMED"
                        "-cp" (System/getProperty "java.class.path") "clojure.main" "-m"
                        "ca.jhuo.harness.uninstall-fixture" (str directory) mode]
                 :timeout-ms 60000 :output-bytes 1048576}))

(deftest removal-crash-recovers-once-and-old-continuations-keep-their-version
  (let [directory (temp-dir) armed? (atom false)
        host (fixture/open! directory {:fault (fn [stage]
                                               (when (and (= :after-commit stage) @armed?)
                                                 (throw (ex-info "Pause committed installation" {:error/type :test/committed}))))})]
    (try
      (let [candidate (candidate! host "candidate" tool-manifest)]
        (reset! armed? true)
        ;; The operator cannot overwrite an already committed activation result
        ;; with a failure fact, even when the observer fails after commit.
        (is (= :command/result-conflict (:error/type (error-data #(app/operate! host "install-pending" candidate)))))
        (is (= [:pending] (mapv :status (store/continuations (:store host) "install-pending")))))
      (finally (app/close! host)))
    (let [crash (child! directory "crash")]
      (is (= [:exited 67] ((juxt :status :exit) crash)) (:stderr crash)))
    (let [recovery (child! directory "resume")]
      (is (= [:exited 0] ((juxt :status :exit) recovery)) (:stderr recovery))
      (when (= 0 (:exit recovery))
        (is (= {:installation-turn 1 :removal-turn 2 :statuses [:completed :completed]
                :active-revision 2 :packages [] :historical-packages 1 :continuations [:completed :completed]}
               (files/decode (:stdout recovery))))))
    (let [host (fixture/open! directory)]
      (try
        (is (= :completed (:status (app/resume! host "remove-crash"))))
        (is (= 2 (:revision (manager/capture! host))))
        (is (= 1 (count (store/continuations (:store host) "remove-crash"))))
        (is (not-any? #(= :model/requested (:event/type %)) (store/events (:store host) "remove-crash")))
        (finally (app/close! host))))))

(deftest concurrent-removals-and-precommit-failure-do-not-partially-publish
  (let [barrier (CountDownLatch. 2) mode (atom nil)
        host (fixture/open! (temp-dir)
                            {:fault (fn [stage]
                                      (when (= :after-prepare stage)
                                        (case @mode
                                          :fail (throw (ex-info "Preparation rejected" {:error/type :test/precommit}))
                                          :race (do (.countDown barrier)
                                                    (when-not (.await barrier 30 TimeUnit/SECONDS)
                                                      (throw (ex-info "Race barrier timed out" {}))))
                                          nil)))})]
    (try
      (operate! host "install-one" (candidate! host "one" tool-manifest))
      (operate! host "install-two" (candidate! host "two" (assoc tool-manifest :plugin-id "tool/keep" :tool-name "keep_sum")))
      (let [args {:action "uninstall" :plugin-id "tool/sum" :expected-revision 2}
            before (store/active-installation (:store host))]
        (reset! mode :fail)
        (testing "A failed prepare leaves the old installation and no continuation"
          (is (= :test/precommit (get-in (app/operate! host "fail" args) [:result :error :code])))
          (is (= before (store/active-installation (:store host))))
          (is (empty? (store/continuations (:store host) "fail"))))
        (reset! mode :race)
        (let [a (future (app/operate! host "race-a" args))
              b (future (app/operate! host "race-b" (assoc args :plugin-id "tool/keep")))
              results [(deref a 60000 ::timeout) (deref b 60000 ::timeout)]]
          (is (= #{:completed :failed} (set (map :status results))))
          (is (= :activation/stale-base (get-in (first (filter #(= :failed (:status %)) results)) [:result :error :code])))
          (is (= 3 (:revision (manager/capture! host))))
          (is (= 1 (count (:packages (store/active-installation (:store host))))))
          (is (= 1 (count (concat (store/continuations (:store host) "race-a") (store/continuations (:store host) "race-b")))))))
      (finally (app/close! host)))))
