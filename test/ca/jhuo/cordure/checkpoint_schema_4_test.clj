(ns ca.jhuo.cordure.checkpoint-schema-4-test
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]))

(def fixture-path "test/fixtures/kernel-schema-3/corpus.edn")

(defn corpus []
  (edn/read-string (slurp (io/file fixture-path))))

(defn fixture-journal [batches]
  (journal/->MemoryJournal
   (atom {:offset (or (:offset/to (last batches)) 0)
          :batches (vec batches)
          :requests (into {} (map (juxt :request-key identity)) batches)
          :event-ids (set (mapcat #(map :event/id (:events %)) batches))})
   (Object.)))

(defn error-type [f]
  (:error/type
   (ex-data
    (try (f) nil (catch clojure.lang.ExceptionInfo error error)))))

(deftest ks21-a-schema-3-corpus-is-content-addressed
  (let [{:keys [checkpoint expected] :as fixture} (corpus)]
    (canonical/assert-content-id! :kernel-schema-3-fixture :fixture/id fixture)
    (is (= "456a777f1d745a48ab28e9d59d525c0154bbf37b"
           (:baseline/commit fixture)))
    (is (= 3 (:schema/version checkpoint)))
    (is (= 37 (count (:state checkpoint))))
    (is (= (:checkpoint/hash expected) (:checkpoint/hash checkpoint)))
    (is (= (:checkpoint/state-root expected)
           (kernel/state-root (:state checkpoint))))
    (is (= (:journal/full-sha256 expected)
           (canonical/sha256 (:journal/full fixture))))
    (is (= (:journal/compacted-sha256 expected)
           (canonical/sha256 (:journal/compacted fixture))))))

(deftest ks21-a-schema-3-full-anchored-and-compacted-replay
  (let [{:keys [checkpoint expected] :as fixture} (corpus)
        full (fixture-journal (:journal/full fixture))
        compacted (fixture-journal (:journal/compacted fixture))
        full-state (coordinator/restore-state full)
        checkpoint-state (coordinator/restore-state full checkpoint)
        compacted-state (coordinator/restore-state compacted checkpoint)]
    (is (= full-state checkpoint-state compacted-state))
    (is (= (:state/root expected) (:kernel/root full-state)))
    (is (= (:journal/head-offset expected) (:journal/offset full-state)))
    (is (= (:request-tombstones expected) (:request-tombstones full-state)))
    (is (= (:catalog-trust-root expected) (:catalog-trust-root full-state)))
    (is (= (:observable expected) (dissoc full-state :kernel/root)))))

(deftest ks21-a-schema-4-is-still-red-before-implementation
  (let [{:keys [checkpoint] :as fixture} (corpus)
        full (fixture-journal (:journal/full fixture))
        v4-state (-> (:state checkpoint)
                     (assoc :kernel/modules {})
                     (assoc :kernel/root nil))
        v4-state (assoc v4-state :kernel/root (kernel/state-root v4-state))
        v4 (-> checkpoint
               (assoc :schema/version 4
                      :state v4-state
                      :kernel/root (:kernel/root v4-state))
               (dissoc :checkpoint/hash))
        v4 (assoc v4 :checkpoint/hash (canonical/sha256 v4))]
    (testing "current schema-3 runtime rejects the approved future shape"
      (is (= :checkpoint/schema-unsupported
             (error-type #(coordinator/restore-state full v4)))))
    (testing "future, legacy schema-2, and KS19-shape are red"
      (doseq [candidate [(assoc v4 :schema/version 999)
                         (assoc v4 :schema/version 2)
                         (update v4 :state assoc :scheduler-timers {})]]
        (is (= :checkpoint/schema-unsupported
               (error-type #(coordinator/restore-state full candidate))))))))
