(ns ca.jhuo.harness.process-integration-test
  (:require [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files LinkOption]))

(defn- pids [path]
  (when (Files/exists path (make-array LinkOption 0))
    (let [text (str/trim (Files/readString path))]
      (when (seq text) (mapv parse-long (str/split text #" +"))))))

(defn- running? [pid]
  (let [handle (java.lang.ProcessHandle/of pid)]
    (and (.isPresent handle) (.isAlive (.get handle))
         ;; A dead orphan may briefly remain as a zombie until PID 1 reaps it.
         (not (str/includes? (try (slurp (str "/proc/" pid "/status")) (catch Exception _ "State:\tZ"))
                             "State:\tZ")))))

(defn- command [path]
  ["/bin/sh" "-c" "sleep 60 & printf '%s %s' \"$$\" \"$!\" > \"$1\"; wait" "test-process" (str path)])

(deftest callback-failure-and-interruption-reap-the-process-tree
  (let [path (.resolve (temp-dir) "callback-pids")
        stopped (atom 0)]
    (is (= :test/callback
           (:error/type (error-data #(process/run! {:argv (command path) :timeout-ms 10000
                                                    :stop! (fn [] (swap! stopped inc))
                                                    :cancelled? (fn []
                                                                  (when (pids path)
                                                                    (throw (ex-info "Callback failed" {:error/type :test/callback}))))})))))
    (is (= 1 @stopped))
    (is (= 2 (count (pids path))))
    (is (not-any? running? (pids path))))
  (let [path (.resolve (temp-dir) "interrupted-pids")
        started (promise) result (promise)
        thread (Thread.
                ^Runnable
                (fn []
                  (let [r (process/run! {:argv (command path) :timeout-ms 10000
                                         :cancelled? (fn [] (when (pids path) (deliver started true)) false)})]
                    (deliver result (assoc r :interrupted? (.isInterrupted (Thread/currentThread)))))))]
    (.start thread)
    (is (= true (deref started 5000 ::timeout)))
    (.interrupt thread)
    (let [r (deref result 10000 ::timeout)]
      (is (= :interrupted (:status r)))
      (is (true? (:interrupted? r)))
      (is (not-any? running? (pids path))))))
