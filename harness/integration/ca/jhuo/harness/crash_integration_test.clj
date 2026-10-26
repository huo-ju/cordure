(ns ca.jhuo.harness.crash-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files FileVisitOption LinkOption CopyOption]))

(defn- child [directory mode & [stage]]
  (process/run! {:argv (cond-> [(str (System/getProperty "java.home") "/bin/java")
                                "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                                "clojure.main" "-m" "ca.jhuo.harness.crash-fixture" (str directory) mode]
                         stage (conj (name stage)))
                  :timeout-ms 240000 :output-bytes 262144}))

(defn- copy-store! [source destination]
  (with-open [paths (Files/walk source (make-array FileVisitOption 0))]
    (doseq [path (.toList paths)]
      (let [target (.resolve destination (.relativize source path))]
        (if (Files/isDirectory path (make-array LinkOption 0))
          (files/mkdirs! target)
          (Files/copy path target (make-array CopyOption 0))))))
  destination)

(defn- wait-for-collected-unit [unit]
  (let [until (+ (System/currentTimeMillis) 18000)]
    (loop []
      (let [r (process/run! {:argv ["/usr/bin/systemctl" "--user" "show" unit "--property=ActiveState" "--value"]
                             :timeout-ms 1000 :output-bytes 4096})]
        (cond
          (not (#{"active\n" "activating\n" "deactivating\n"} (:stdout r))) true
          (> (System/currentTimeMillis) until) false
          :else (do (Thread/sleep 50) (recur)))))))

(deftest abrupt-jvm-exit-recovers-all-persistence-boundaries
  (let [prepared (temp-dir)
        ready (child prepared "prepare")
        scenarios
        [{:stage :model-request :fresh? true :revision 0 :packages 0}
         {:stage :package-writing :fresh? true :revision 0 :packages 0}
         {:stage :package-published :fresh? true :revision 0 :packages 0}
         {:stage :validation-worker :fresh? true :revision 0 :packages 1}
         {:stage :evaluation-recorded :fresh? true :revision 0 :packages 1}
         {:stage :publication-prepared :revision 0 :packages 1}
         {:stage :publication-before-commit :revision 0 :packages 1}
         {:stage :publication-transaction :revision 0 :packages 1}
         {:stage :publication-committed :revision 1 :packages 1}
         {:stage :activation-before-end :revision 1 :packages 1}
         {:stage :continuation-pending :revision 1 :packages 1}
         {:stage :continuation-claim :revision 1 :packages 1}
         {:stage :continuation-request :revision 1 :packages 1}
         {:stage :pure-tool-worker :revision 1 :packages 1}]]
    (is (= [:exited 0] ((juxt :status :exit) ready)) (:stderr ready))
    (is (= :prepared (:status (files/decode (:stdout ready)))))
    (doseq [{:keys [stage fresh? revision packages]} scenarios]
      (testing (name stage)
        (let [directory (temp-dir)
              _ (when-not fresh? (copy-store! prepared directory))
              crashed (child directory "crash" stage)]
          (is (= [:exited 67] ((juxt :status :exit) crashed)) (str stage " " (:stderr crashed)))
          (let [marker (files/decode (files/read-bounded (.resolve directory "crash-marker.edn") 4096))]
            (is (= stage (:stage marker)))
            (when-let [unit (:unit marker)]
              (is (= :active (:unit-state marker)))
              (is (wait-for-collected-unit unit) "An orphaned worker must terminate within its service deadline")))
          (with-open [s (store/open! directory)]
            (is (= revision (:revision (store/active-installation s))))
            (is (= packages (count (store/records s :packages))))
            (when (= :continuation-claim stage)
              (is (= [:pending] (mapv :status (store/continuations s "crash")))))
            (when (= :continuation-request stage)
              (is (= [:claimed] (mapv :status (store/continuations s "crash"))))))
          (let [resumed (child directory "resume")]
            (is (= [:exited 0] ((juxt :status :exit) resumed)) (str stage " " (:stderr resumed)))
            (is (= #{"read" "glob" "grep" "write" "edit" "exec" "exec_output"}
                   (set (:coding-tools (files/decode (:stdout resumed))))))
            (is (= :completed (:status (files/decode (:stdout resumed))))))
          (with-open [s (store/open! directory)]
            (let [events (store/events s "crash") state (agent/replay nil events)]
              (is (= :completed (:last-status state)))
              (is (= 1 (:revision (store/active-installation s))))
              (is (= 1 (count (store/records s :packages))))
              (is (= [:completed] (mapv :status (store/continuations s "crash"))))
              (is (= 2 (count (filter #(= :turn/start (:event/type %)) events))))
              (is (empty? (store/query s "SELECT id FROM commands WHERE status != 'settled'" [])))
              (is (= 1 (:candidate-count state)))
              (when (#{:model-request :continuation-request} stage)
                (is (= 7 (:model-requests state)))))))))))
