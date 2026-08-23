(ns ca.jhuo.cordure.fresh-jvm-schema-4
  "Independent-JVM admission of the frozen schema-3 corpus by a schema-4 runtime."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def append-batch-keys
  [:journal/format-version :batch/id :request-key :expected-offset
   :events :reply])

(defn append-corpus! [journal-store batches]
  (doseq [batch batches]
    (let [result (journal/append-batch!
                  journal-store (select-keys batch append-batch-keys))]
      (when-not (= batch (:batch result))
        (throw (ex-info "FileJournal changed a frozen schema-3 batch"
                        {:error/type :ks21/frozen-batch-drift
                         :request-key (:request-key batch)})))))
  journal-store)

(defn -main [directory]
  (let [fixture (edn/read-string
                 (slurp (io/file "test/fixtures/kernel-schema-3/corpus.edn")))
        journal-path (str (io/file directory "schema-3.journal"))
        checkpoint-path (str (io/file directory "schema-4.checkpoint"))
        journal-store (append-corpus! (journal/file-journal journal-path)
                                      (:journal/full fixture))
        legacy-bytes (canonical/canonical-bytes (:checkpoint fixture))
        full-state (coordinator/restore-state journal-store)
        legacy-state (coordinator/restore-state journal-store
                                                (:checkpoint fixture))
        runtime (coordinator/trusted-coordinator
                 journal-store (:checkpoint fixture) [(:catalog fixture)]
                 (:bootstrap-secret fixture))
        checkpoint (coordinator/create-checkpoint! runtime :ks21-fresh-v4 23)
        anchored-state (coordinator/read-kernel-state runtime)
        _ (journal/write-checkpoint! checkpoint-path checkpoint)
        _ (journal/compact-file-journal!
           journal-store (:journal/offset (:state checkpoint))
           (constantly false))
        _ (coordinator/close-coordinator! runtime)
        reopened (journal/file-journal journal-path)
        persisted (journal/read-checkpoint checkpoint-path)
        compacted-state (coordinator/restore-state reopened persisted)
        report {:status :passed
                :schema/read #{3 4}
                :schema/write (:schema/version persisted)
                :journal/format (set (map :journal/format-version
                                          (journal/read-batches reopened 0 nil)))
                :legacy/bytes-unchanged?
                (= (seq legacy-bytes)
                   (seq (canonical/canonical-bytes (:checkpoint fixture))))
                :full-checkpoint/equal? (= full-state legacy-state)
                :compacted/equal? (= compacted-state anchored-state)
                :state/root (:kernel/root compacted-state)
                :journal/offset (:journal/offset compacted-state)}]
    (when-not (every? true?
                      [(:legacy/bytes-unchanged? report)
                       (:full-checkpoint/equal? report)
                       (:compacted/equal? report)])
      (throw (ex-info "Fresh-JVM schema-4 corpus matrix failed" report)))
    (prn report)))
