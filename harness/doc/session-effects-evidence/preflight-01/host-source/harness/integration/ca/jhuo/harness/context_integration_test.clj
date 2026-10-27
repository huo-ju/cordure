(ns ca.jhuo.harness.context-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.context-fixture :as fixture]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is]]))

(deftest completed-summary-and-prepared-request-survive-a-new-jvm
  (let [directory (temp-dir) host (fixture/open! directory)
        completed-summary (atom nil) prepared (atom nil) notifications (atom [])]
    (try
      (app/run-task! host "session" (apply str (repeat 250 "Earlier constraint. ")))
      (is (= :test/pause
             (:error/type
              (error-data
               #(app/run-task! host "session" "Continue the current goal."
                               {:on-event (fn [event]
                                            (is (some (fn [fact] (= (:event/id fact) (:event/id event)))
                                                      (store/events (:store host) "session")))
                                            (swap! notifications conj (:event/id event))
                                            (throw (Exception. "observer cannot undo a committed fact")))
                                :before-execute
                                (fn [command]
                                  (when (and (not (:purpose command))
                                             (:context/summary (app/session-state host "session")))
                                    (reset! prepared command)
                                    (throw (ex-info "Stop after committed compaction" {:error/type :test/pause}))))})))))
      (reset! completed-summary (:context/summary (app/session-state host "session")))
      (is (map? @completed-summary))
      (is (= :awaiting-model (:phase (app/session-state host "session"))))
      (is (= (count @notifications) (count (distinct @notifications))))
      (finally (app/close! host)))
    (let [result (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                                     "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                                     "clojure.main" "-m" "ca.jhuo.harness.context-fixture" (str directory)]
                                :timeout-ms 60000 :output-bytes 1048576})
          value (when (= 0 (:exit result)) (files/decode (:stdout result)))
          requests (keep :command (:events value))
          retried (last requests)]
      (is (= [:exited 0] ((juxt :status :exit) result)) (:stderr result))
      (is (= :completed (:status value)))
      (is (= @completed-summary (:before value) (:after value)))
      (is (= 1 (count (filter #(= :context/summary (:purpose %)) requests))))
      (is (= 2 (:attempt retried)))
      (is (= (:command/id @prepared) (:command/id retried)))
      (is (= (:context/selection @prepared) (:context/selection retried)))
      (is (= (:messages @prepared) (:messages retried))))))

(deftest partial-summary-resumes-its-exact-fragment-in-a-new-jvm
  (let [directory (temp-dir) host (fixture/open! directory {:summary-input-bytes 512})
        prepared (atom nil) progress (atom nil)]
    (try
      (app/run-task! host "session" (apply str (repeat 200 "先前约束😀 ")))
      (is (= :test/pause
             (:error/type
              (error-data
               #(app/run-task! host "session" "Keep the current goal."
                               {:limits {:max-model-requests nil}
                                :before-execute
                                (fn [command]
                                  (when (and (= :context/summary (:purpose command))
                                             (:context/work (app/session-state host "session")))
                                    (reset! prepared command)
                                    (reset! progress (:context/work (app/session-state host "session")))
                                    (throw (ex-info "Pause after one complete fragment" {:error/type :test/pause}))))})))))
      (is (pos-int? (:offset @progress)))
      (is (nil? (:context/summary (app/session-state host "session"))))
      (finally (app/close! host)))
    (let [result (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                                     "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                                     "clojure.main" "-m" "ca.jhuo.harness.context-fixture" (str directory) "512"]
                                :timeout-ms 60000 :output-bytes 1048576})
          value (when (= 0 (:exit result)) (files/decode (:stdout result)))
          requests (keep :command (:events value))
          retried (first (filter #(= 2 (:attempt %)) requests))]
      (is (= [:exited 0] ((juxt :status :exit) result)) (:stderr result))
      (is (= :completed (:status value)))
      (is (= @progress (:work-before value)))
      (is (nil? (:work-after value)))
      (is (map? (:after value)))
      (is (> (count (filter #(= :context/summary (:purpose %)) requests)) 3))
      (is (= (:command/id @prepared) (:command/id retried)))
      (is (= (:context/selection @prepared) (:context/selection retried)))
      (is (= (:messages @prepared) (:messages retried))))))
