(ns ca.jhuo.harness.coding-crash-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files LinkOption]))

(defn- child [directory mode stage interruption]
  (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                        "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                        "clojure.main" "-m" "ca.jhuo.harness.coding-crash-fixture"
                        (str directory) mode (name stage) (or interruption "none")]
                 :timeout-ms 60000 :output-bytes 262144}))

(deftest new-jvm-reconciles-file-effects-and-never-reexecutes-a-command
  (doseq [[stage interruption expected-result]
          [[:write-request nil "applied"]
           [:edit-published nil "reconciled"]
           [:edit-published "deadline" "reconciled"]
           [:edit-request "cancel" :task/cancelled]
           [:exec-request nil "unknown"]
           [:exec-running "cancel" "unknown"]
           [:exec-receipt nil "exited"]
           [:exec-settled nil "exited"]]]
    (testing (str stage " " interruption)
      (let [directory (temp-dir)
            crashed (child directory "crash" stage nil)
            code (.resolve directory "workspace/code.clj")
            modified (Files/getLastModifiedTime code (make-array LinkOption 0))]
        (is (= [:exited 67] ((juxt :status :exit) crashed)) (:stderr crashed))
        (is (= stage (:stage (files/decode (files/read-bounded (.resolve directory "crash.edn") 4096)))))
        (let [resumed (child directory "resume" stage interruption)]
          (is (= [:exited 0] ((juxt :status :exit) resumed)) (:stderr resumed))
          (is (= (if interruption :incomplete :completed) (:status (files/decode (:stdout resumed))))))
        (let [before (with-open [s (store/open! (.resolve directory "store"))] (store/events s "crash"))
              repeated (child directory "resume" stage nil)
              after (with-open [s (store/open! (.resolve directory "store"))] (store/events s "crash"))]
          (is (= [:exited 0] ((juxt :status :exit) repeated)) (:stderr repeated))
          (is (= before after) "Idle recovery in another JVM must not append facts or repeat effects."))
        (with-open [s (store/open! (.resolve directory "store"))]
          (let [events (store/events s "crash")
                results (filter #(and (#{:tool/result :tool/failed} (:event/type %)) (not= "read" (:tool %))) events)
                result (:result (last results))]
            (is (= 1 (count results)))
            (is (= expected-result (or (:status result) (get-in result [:error :code]))) (pr-str result))
            (is (empty? (store/query s "SELECT id FROM commands WHERE status != 'settled'" [])))
            (is (= :idle (:phase (agent/replay nil events))))
            (when (= stage :edit-published)
              (is (= "(+ 1 3)\n" (slurp (str code))))
              (is (= modified (Files/getLastModifiedTime code (make-array LinkOption 0)))))
            (when (= stage :edit-request) (is (= "(+ 1 2)\n" (slurp (str code)))))
            (when (= stage :write-request)
              (is (= "created" (slurp (str (.resolve directory "workspace/created.txt"))))))
            (when (#{:exec-running :exec-receipt :exec-settled} stage)
              (is (= "once\n" (slurp (str (.resolve directory "workspace/counter")))))
              (is (= (= stage :exec-settled) (not (:recovered result)))))
            (when (= stage :exec-request)
              (is (Files/notExists (.resolve directory "workspace/counter") (make-array LinkOption 0))))))))))
