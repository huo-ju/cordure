(ns ca.jhuo.cordure.checkpoint-schema-4-test
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.module-runtime-test :as module-fixtures]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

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
        compacted-state (coordinator/restore-state compacted checkpoint)
        legacy-state (if (contains? full-state :kernel/modules)
                       (checkpoint-schema/project-state-for-schema 3 full-state)
                       full-state)]
    (is (= full-state checkpoint-state compacted-state))
    (is (= (:state/root expected) (:kernel/root legacy-state)))
    (is (= (:journal/head-offset expected) (:journal/offset full-state)))
    (is (= (:request-tombstones expected) (:request-tombstones full-state)))
    (is (= (:catalog-trust-root expected) (:catalog-trust-root full-state)))
    (is (= (:observable expected) (dissoc legacy-state :kernel/root)))))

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
    (if (= 3 kernel/checkpoint-schema-version)
      (do
        (is (= :checkpoint/schema-unsupported
               (error-type #(coordinator/restore-state full v4))))
        (doseq [candidate [(assoc v4 :schema/version 999)
                           (assoc v4 :schema/version 2)
                           (update v4 :state assoc :scheduler-timers {})]]
          (is (= :checkpoint/schema-unsupported
                 (error-type #(coordinator/restore-state full candidate))))))
      (do
        (is (= :checkpoint/unanchored
               (error-type #(coordinator/restore-state full v4))))
        (is (= :checkpoint/schema-unsupported
               (error-type #(coordinator/restore-state
                             full (assoc v4 :schema/version 999)))))
        (is (= :checkpoint/schema-unsupported
               (error-type #(coordinator/restore-state
                             full (assoc v4 :schema/version 2)))))
        (is (= :checkpoint/state-grammar
               (error-type #(coordinator/restore-state
                             full (update v4 :state assoc
                                          :scheduler-timers {})))))))))

(deftest ks21-b-versioned-state-grammar-and-migration
  (let [v3 (get-in (corpus) [:checkpoint :state])
        before v3
        context (checkpoint-schema/empty-runtime-context)
        v4a (checkpoint-schema/migrate-state context 3 4 v3)
        v4b (checkpoint-schema/migrate-state context 3 4 v3)
        projected (checkpoint-schema/project-state-for-schema 3 v4a)]
    (is (= #{3 4} checkpoint-schema/readable-schema-versions))
    (is (= 37 (count checkpoint-schema/schema-3-root-keys)))
    (is (= 38 (count checkpoint-schema/schema-4-root-keys)))
    (is (= before v3) "migration does not mutate its input")
    (is (= v4a v4b) "migration is deterministic")
    (is (= {} (:kernel/modules v4a)))
    (is (= (dissoc v4a :kernel/modules :kernel/root)
           (dissoc v3 :kernel/root)))
    (is (= v3 projected))
    (is (= (:kernel/root v3)
           (checkpoint-schema/state-root-for-schema 3 v3)))
    (is (= (:kernel/root v4a)
           (checkpoint-schema/state-root-for-schema 4 v4a)))))

(deftest ks21-b-schema-mutations-fail-closed
  (let [v3 (get-in (corpus) [:checkpoint :state])
        context (checkpoint-schema/empty-runtime-context)
        v4 (checkpoint-schema/migrate-state context 3 4 v3)]
    (doseq [version [2 999 "4"]]
      (is (= :checkpoint/schema-unsupported
             (error-type #(checkpoint-schema/assert-state-for-schema!
                           context version (Object.))))))
    (doseq [mutated [(assoc v3 :kernel/modules {})
                     (dissoc v3 :audit)
                     (assoc v3 :unknown/root-slot {})]]
      (is (= :checkpoint/state-grammar
             (error-type #(checkpoint-schema/assert-state-for-schema!
                           context 3 mutated)))))
    (doseq [mutated [(dissoc v4 :kernel/modules)
                     (assoc v4 :scheduler-timers {})]]
      (is (= :checkpoint/state-grammar
             (error-type #(checkpoint-schema/assert-state-for-schema!
                           context 4 mutated)))))
    (is (= :checkpoint/migration-missing
           (error-type #(checkpoint-schema/migrate-state
                         context {} 3 4 v3))))
    (is (= :kernel/non-strict-edn
           (error-type #(checkpoint-schema/assert-state-for-schema!
                         context 4 (assoc v4 :audit [(fn [])])))))
    (is (= :module/runtime-required
           (error-type #(checkpoint-schema/assert-state-for-schema!
                         nil 4 (assoc v4 :kernel/modules {:future {}})))))
    (is (= :module/persistence-not-enabled
           (error-type #(checkpoint-schema/assert-state-for-schema!
                         context 4
                         (assoc v4 :kernel/modules {:future {}})))))))

(deftest ks21-c-historical-schema-3-anchors-replay-exactly-in-v4
  (let [{:keys [checkpoint expected] :as fixture} (corpus)
        context (checkpoint-schema/empty-runtime-context)
        full (fixture-journal (:journal/full fixture))
        compacted (fixture-journal (:journal/compacted fixture))
        from-genesis (coordinator/restore-state-with-context full context)
        from-checkpoint (coordinator/restore-state-with-context
                         full checkpoint context)
        from-compacted (coordinator/restore-state-with-context
                        compacted checkpoint context)
        projected (checkpoint-schema/project-state-for-schema 3 from-genesis)]
    (is (= from-genesis from-checkpoint from-compacted))
    (is (= {} (:kernel/modules from-genesis)))
    (is (= (:observable expected) (dissoc projected :kernel/root)))
    (is (= (:state/root expected) (:kernel/root projected)))
    (is (= (:journal/head-offset expected) (:journal/offset from-genesis)))
    (is (= (:journal/full-sha256 expected)
           (canonical/sha256 (journal/read-batches full 0 nil))))))

(deftest ks21-c-replay-context-is-not-an-application-marker
  (let [{:keys [checkpoint] :as fixture} (corpus)
        log (fixture-journal (:journal/full fixture))
        runtime (coordinator/trusted-coordinator
                 log checkpoint [(:catalog fixture)] (:bootstrap-secret fixture))
        before (journal/read-batches log 0 nil)
        command {:command/type :checkpoint/anchor
                 :checkpoint {:replay/context true}}]
    (is (= :checkpoint/trusted-ingress-required
           (error-type #(coordinator/submit-command!
                         runtime command "ks21-forged-replay-context"))))
    (is (= before (journal/read-batches log 0 nil)))))

(deftest ks21-c-legacy-anchor-after-modules-and-missing-context-fail
  (let [v3 (get-in (corpus) [:checkpoint :state])
        context (checkpoint-schema/empty-runtime-context)
        v4 (checkpoint-schema/migrate-state context 3 4 v3)
        module-bearing (assoc v4 :kernel/modules {:future {}})]
    (is (= :module/runtime-required
           (error-type #(checkpoint-schema/assert-state-for-schema!
                         nil 4 module-bearing))))
    (is (= :checkpoint/legacy-anchor-after-modules
           (error-type #(checkpoint-schema/project-state-for-schema
                         3 module-bearing))))))

(defn module-catalog []
  (let [semantic (assoc (dissoc module-fixtures/legacy-catalog :catalog/id)
                        :module-specs
                        [module-fixtures/echo-spec module-fixtures/quota-spec])]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(deftest ks21-c-module-catalog-requires-exact-installed-host-before-write
  (let [log (journal/memory-journal)
        catalog (module-catalog)
        secret "ks21-module-context-authority-2026"
        before (journal/read-batches log 0 nil)]
    (is (= :module/runtime-required
           (error-type #(coordinator/trusted-coordinator
                         log [catalog] secret))))
    (is (= before (journal/read-batches log 0 nil)))
    (let [host (module-runtime/inert-host
                module-fixtures/registry
                [module-fixtures/echo-spec module-fixtures/quota-spec])
          context (checkpoint-schema/runtime-context
                   host [module-fixtures/echo-spec module-fixtures/quota-spec])
          runtime (coordinator/trusted-coordinator-with-context
                   log [catalog] secret context)]
      (is (= {} (:kernel/modules
                 (coordinator/read-kernel-state runtime))))
      (is (pos? (journal/last-offset log))))))

(deftest ks21-c-failed-context-restart-does-not-steal-active-writer
  (let [{:keys [checkpoint] :as fixture} (corpus)
        log (fixture-journal (:journal/full fixture))
        old-runtime (coordinator/trusted-coordinator
                     log checkpoint [(:catalog fixture)]
                     (:bootstrap-secret fixture))
        context (checkpoint-schema/empty-runtime-context)
        future (assoc checkpoint :schema/version 999)
        before (journal/read-batches log 0 nil)]
    (is (= :checkpoint/schema-unsupported
           (error-type #(coordinator/trusted-coordinator-with-context
                         log future [(:catalog fixture)]
                         (:bootstrap-secret fixture) context))))
    (is (= before (journal/read-batches log 0 nil)))
    (is (= {:status :recorded}
           (coordinator/submit-command!
            old-runtime {:command/type :audit/record
                         :record {:fixture/step :old-writer-survives}}
            "ks21-old-writer-survives")))))

(deftest ks21-d-writes-v4-only-and-preserves-v3-artifacts
  (let [{legacy-checkpoint :checkpoint :as fixture} (corpus)
        legacy-bytes (canonical/canonical-bytes legacy-checkpoint)
        legacy-log (fixture-journal (:journal/full fixture))
        restored-v3 (coordinator/restore-state legacy-log legacy-checkpoint)
        log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator
                 log [(:catalog fixture)] (:bootstrap-secret fixture))
        checkpoint (coordinator/create-checkpoint! runtime :ks21-v4 22)
        restored-v4 (coordinator/restore-state log checkpoint)]
    (is (= 4 kernel/checkpoint-schema-version))
    (is (= #{3 4} checkpoint-schema/readable-schema-versions))
    (is (= 38 (count (kernel/initial-state))))
    (is (= {} (:kernel/modules (kernel/initial-state))))
    (is (= {} (:kernel/modules restored-v3)))
    (is (= (seq legacy-bytes)
           (seq (canonical/canonical-bytes legacy-checkpoint)))
        "online migration never rewrites the v3 artifact")
    (is (= 4 (:schema/version checkpoint)))
    (is (= {} (get-in checkpoint [:state :kernel/modules])))
    (is (= (dissoc restored-v4 :checkpoint-anchors :request-tombstones
                   :event-tombstones :journal/offset :kernel/root)
           (dissoc (:state checkpoint)
                   :checkpoint-anchors :request-tombstones
                   :event-tombstones :journal/offset :kernel/root)))
    (is (every? #(= 2 (:journal/format-version %))
                (journal/read-batches log 0 nil)))))
