(ns ca.jhuo.harness.storage-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.support :refer [temp-dir manifest error-data]]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest schemas-enforce-declared-data-and-reject-unknown-vocabulary
  (is (= {:a [1 "text"]} (schema/read-json "{\"a\":[1,\"text\"]}")))
  (is (= :schema/json-trailing (:error/type (error-data #(schema/read-json "{} {}")))))
  (let [s (contracts/object-schema {:value {:type "integer" :minimum 1}} [:value])]
    (is (= {:value 2} (schema/validate! s {:value 2})))
    (is (= :schema/invalid (:error/type (error-data #(schema/validate! s {:value 0})))))
    (is (= :schema/invalid (:error/type (error-data #(schema/validate! s {:value 1 :hidden true})))))
    (is (= :schema/unsupported (:error/type (error-data #(schema/assert-schema! {:type "string" :pattern "x"}))))))
  (is (= :schema/json (:error/type (error-data #(schema/json-value {:a 1 "a" 2})))))
  (is (= :package/manifest (:error/type (error-data #(tasks/resolve! (seed/task-registry) (assoc manifest :capabilities ["transitive"])))))))

(deftest immutable-packages-survive-reopen-and-detect-corruption
  (let [root (temp-dir)
        source "(ns plugin) (defn check [_] {:violations []})"
        package-id
        (with-open [s (store/open! root)]
          (is (= :store/locked (:error/type (error-data #(store/open! root)))))
          (let [one (packages/save! s "runtime-v1" "command-1" manifest source)]
            (is (= one (packages/save! s "runtime-v1" "command-1" manifest source)))
            (is (= 1 (count (store/records s :packages))))
            (is (= :package/immutable-conflict
                   (:error/type (error-data #(packages/save! s "runtime-v1" "command-1" manifest "changed")))))
            (:package-id one)))]
    (with-open [s (store/open! root)]
      (is (= source (:source (packages/verify! s package-id "runtime-v1"))))
      (is (= :package/incompatible (:error/type (error-data #(packages/verify! s package-id "runtime-v2")))))
      (spit (str (.resolve (packages/directory s package-id) "plugin.clj")) "corrupt")
      (is (= :package/corrupt (:error/type (error-data #(packages/verify! s package-id "runtime-v1")))))
      (Files/delete (.resolve (packages/directory s package-id) "plugin.clj"))
      (is (= :artifact/not-regular (:error/type (error-data #(packages/verify! s package-id "runtime-v1"))))))))

(deftest workspace-snapshots-reject-escape-symlinks-and-oversize-content
  (let [root (temp-dir) outside (temp-dir)
        source "(ns example)"
        target (files/write-new! (.resolve outside "outside.clj") source)]
    (files/write-new! (.resolve root "inside.clj") source)
    (Files/createSymbolicLink (.resolve root "link.clj") target (make-array FileAttribute 0))
    (Files/createSymbolicLink (.resolve root "linked") outside (make-array FileAttribute 0))
    (is (= [{:path "inside.clj" :content source}] (files/snapshot root ["inside.clj"] 100)))
    (doseq [path ["../outside.clj" (str target)]]
      (is (= :snapshot/path (:error/type (error-data #(files/snapshot root [path] 100))))))
    (doseq [path ["link.clj" "linked/outside.clj"]]
      (is (= :snapshot/symlink (:error/type (error-data #(files/snapshot root [path] 100))))))
    (is (= :artifact/too-large (:error/type (error-data #(files/snapshot root ["inside.clj"] 3)))))))

(deftest sqlite-transactions-and-command-settlement-are-atomic
  (with-open [s (store/open! (temp-dir))]
    (is (thrown? Exception
                 (store/transaction! s (fn [s]
                                         (store/set-meta! s "value" 1)
                                         (throw (Exception. "fault"))))))
    (is (nil? (store/meta-value s "value")))
    (let [c {:command/id "c" :request/id "c/1" :attempt 1 :command/type :tool/invoke
             :tool "check" :call/id "call"}
          request (protocol/requested-event c)
          result (protocol/result-event c {:value 1})]
      (store/record-event! s "session" request)
      (is (= :command/in-flight (:error/type (error-data #(store/record-event! s "session" request)))))
      (is (= :command/stale-result (:error/type (error-data #(store/record-event! s "session" (assoc result :attempt 2))))))
      (let [settled (store/record-event! s "session" result)]
        (is (= settled (store/record-event! s "session" result)))
        (is (= :settled (:status (store/command s "c"))))
        (is (= [1 2] (mapv :event/seq (store/events s "session"))))))))

(deftest interrupted-command-retries-with-one-identity-and-new-attempt
  (with-open [s (store/open! (temp-dir))]
    (let [c {:command/id "c" :request/id "c/1" :attempt 1 :command/type :model/request}]
      (store/record-event! s "session" (protocol/requested-event c))
      (is (= 1 (count (store/interrupt-commands! s "session"))))
      (is (empty? (store/interrupt-commands! s "session")))
      (store/record-event! s "session" (protocol/requested-event (assoc c :request/id "c/2" :attempt 2)))
      (is (= :command/stale-result
             (:error/type (error-data #(store/record-event! s "session" (protocol/result-event c {:type :final :content "late"})))))))))

(deftest incremental-events-are-complete-ordered-and-transactional
  (with-open [s (store/open! (temp-dir))]
    (let [queued (fn [id] {:event/id id :event/type :input/queued
                           :input/id id :content id :mode :follow-up})]
      (is (empty? (store/events-since s "session" 0)))
      (store/transaction! s (fn [s]
                              (doseq [n (range 1027)]
                                (store/record-event! s "session" (queued (str "input-" n))))))
      (store/record-event! s "other" (queued "other-input"))
      (let [all (store/events s "session")
            prefix (subvec all 0 3)
            suffix (store/events-since s "session" 3)]
        (is (= 1024 (count suffix)))
        (is (= all (into prefix suffix)))
        (is (= (vec (range 4 1028)) (mapv :event/seq suffix)))
        (is (= (agent/replay all) (reduce agent/apply-event (agent/replay prefix) suffix))))
      (is (thrown? Exception
                   (store/transaction! s (fn [s]
                                           (store/record-event! s "session" (queued "rolled-back"))
                                           (throw (Exception. "rollback"))))))
      (is (empty? (store/events-since s "session" 1027)))
      (let [next (store/record-event! s "session" (queued "committed"))]
        (is (= 1028 (:event/seq next)))
        (is (= [next] (store/events-since s "session" 1027)))))))

(deftest future-store-formats-and-opaque-values-are-rejected
  (let [root (temp-dir)]
    (with-open [s (store/open! root)] (store/execute! s "PRAGMA user_version=2" []))
    (is (= :store/version (:error/type (error-data #(store/open! root))))))
  (is (= :store/opaque-value (:error/type (error-data #(files/encode {:function identity}))))))
