(ns ca.jhuo.cordure-test
  (:require [ca.jhuo.cordure]
            [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.adapter.database :as database-adapter]
            [ca.jhuo.cordure.adapter.database-file :as file-database]
            [ca.jhuo.cordure.adapter.process :as process-adapter]
            [ca.jhuo.cordure.adapter.workspace :as workspace-adapter]
            [ca.jhuo.cordure.application :as application]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.capability :as capability]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.examples :as examples]
            [ca.jhuo.cordure.fold :as fold]
            [ca.jhuo.cordure.gate-evidence :as gate-evidence]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.kernel.outbox :as kernel-outbox]
            [ca.jhuo.cordure.kernel.recovery :as kernel-recovery]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.merkle :as merkle]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.progress-spec :as progress-spec]
            [ca.jhuo.cordure.proposal :as proposal]
            [ca.jhuo.cordure.provider :as provider]
            [ca.jhuo.cordure.recovery :as recovery]
            [ca.jhuo.cordure.reducer :as reducer]
            [ca.jhuo.cordure.repository :as repository]
            [ca.jhuo.cordure.root :as root]
            [ca.jhuo.cordure.sandbox :as sandbox]
            [ca.jhuo.cordure.secret :as secret]
            [ca.jhuo.cordure.supervisor :as supervisor]
            [ca.jhuo.cordure.validation :as validation]
            [ca.jhuo.cordure.inspector :as inspector]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [cordure.reference-paper-model :as paper])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def catalog
  (let [process-adapters
        #{:mock :process :test :concurrent :free :invalid
          :s8 :s8-prod :s8-abort :s8-supervisor
          :s10-inspect :s10-late :s10-process
          :s11-inspection :s12-inspection :s12-owner :s12-oracle
          :s12-recovery :s13-owner :s13-post
          :s13-failed :s13-conflict :s13-unknown
          :s14-partial :s14-nil :s14-throw :s14-late
          :s15-process :s15-cleanup :s16-late}
        contracts
        (into {}
              (for [adapter-id process-adapters
                    :let [handler (if (= :mock adapter-id)
                                    :mock/release :process/terminate)
                          key [adapter-id :process/start :release]]]
                [key {:adapter-contract/version 1
                      :adapter adapter-id :operation :process/start
                      :recovery/type :release :handler handler
                      :handler/version 1}]))
        semantic {:node-types #{:value :fact-producer :reducer :process
                                :resource :switch :emission :legacy}
                  :compiler/version "2"
                  :adapter-contracts contracts}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def ^:private bootstrap-secret
  "cordure-test-bootstrap-authority-2026-08-17")

(defn- trusted-dispatcher [runtime adapters policies]
  (dispatcher/dispatcher runtime adapters policies bootstrap-secret))

(defn- test-process-identity [intent pid]
  {:pid pid :start-instant (str "test-start-" pid)
   :operation/id (:operation/id intent) :intent/id (:intent/id intent)
   :effect/owner (:effect/owner intent)
   :subject/id (canonical/content-id
                :process-subject
                (select-keys intent adapter/intent-subject-fields))})

(defn- test-journal-batch [request-key expected-offset events reply]
  (let [event-bodies (mapv #(dissoc % :event/id :event/schema) events)
        command (if (and (= 1 (count event-bodies))
                         (= :audit/recorded
                            (:event/type (first event-bodies))))
                  {:command/type :audit/record
                   :record (:record (first event-bodies))}
                  {:command/type :test/unproducible})
        request-body {:event/type :request/committed
                      :request-key request-key :reply reply :command command}
        bodies (conj event-bodies request-body)
        events (mapv (fn [index body]
                       (assoc body
                              :event/id
                              (canonical/content-id
                               :event {:request-key request-key
                                       :index index :event body})
                              :event/schema
                              (or (:event/schema (nth events index nil)) 1)))
                     (range) bodies)]
    {:journal/format-version journal/journal-format-version
     :batch/id (journal/batch-id request-key events)
     :request-key request-key :expected-offset expected-offset
     :events events :reply reply}))

(defn- trusted-replayed-runtime
  "Fresh-JVM tests reconstruct the deployment's exact persisted Catalog input,
   then still have to present the independent bootstrap secret. Production
   startup receives this Catalog vector from deployment configuration."
  ([journal-store]
   (let [state (coordinator/restore-state journal-store)
         catalogs (vec (vals (:trusted-catalogs state)))]
     (coordinator/trusted-coordinator journal-store catalogs bootstrap-secret)))
  ([journal-store checkpoint]
   (let [state (coordinator/restore-state journal-store checkpoint)
         catalogs (vec (vals (:trusted-catalogs state)))]
     (coordinator/trusted-coordinator journal-store checkpoint catalogs
                                      bootstrap-secret))))

(def program-form
  {:definitions
   {:provider {:kind :resource :provides {:service :interface/service-v1}}
    :consumer {:kind :process :requires {:service :interface/service-v1}}}
   :wiring {:consumer/service :provider}
   :resources {}
   :policies {}})

(def ^:private dispatcher-record-receipt!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'record-receipt!))
(def ^:private maintenance-release-plan!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'plan-maintenance-lease-release!))
(def ^:private submit-internal-generation-release!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'submit-internal-generation-release!))
(def ^:private release-generation-continuation!
  (ns-resolve 'ca.jhuo.cordure.lifecycle
              'release-generation-continuation!))
(def ^:private dispatcher-authority-count
  (ns-resolve 'ca.jhuo.cordure.coordinator 'dispatcher-authority-count))
(def ^:private dispatcher-capability-count
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'dispatcher-capability-count))
(def ^:private submit-recovery-admission!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'submit-recovery-admission!))
(def ^:private submit-process-stop-admission!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'submit-process-stop-admission!))
(def ^:private open-recovery-session!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'open-recovery-session!))
(def ^:private close-recovery-session!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'close-recovery-session!))

(declare assert-journal-effect-fold!)

(defn- record-test-receipt!
  "White-box harness for Kernel receipt corpus. Production code has no such
   ambient API; public-boundary tests below assert that absence explicitly."
  [runtime receipt request-key]
  (let [intent-dispatcher (trusted-dispatcher runtime {} {})]
    (try
      (dispatcher-record-receipt! intent-dispatcher receipt request-key)
      (finally
        (dispatcher/close-dispatcher! intent-dispatcher)))))

(defn ^{:cordure/runtime-version 1} catalog-runtime-increment [value]
  (inc value))

(deftest canonical-program-pipeline
  (testing "semantic map order does not affect a Program identity"
    (let [a (program/normalize-program catalog program-form)
          b (program/normalize-program catalog
                                       (into (array-map) (reverse (seq program-form))))
          ir (program/validate-ir catalog a)
          build (program/build-artifact catalog ir :jvm)]
      (is (= (:program/id a) (:program/id b)))
      (is (canonical/content-id? :program (:program/id a)))
      (is (= (:program/id a) (:ir/program-id ir)))
      (is (canonical/content-id? :build (:build/id build)))))
  (testing "reader accepts data but rejects host interop"
    (is (= {:x '(fn [x] (+ x 1))}
           (program/read-program-form catalog "{:x (fn [x] (+ x 1))}")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Host interop"
                          (program/read-program-form
                           catalog "{:x (java.lang.System/exit 0)}"))))
  (testing "registered tagged literals normalize to plain canonical EDN"
    (is (= {:x {:cordure/tag :example/value :cordure/value {:n 1}}}
           (program/read-program-form (assoc catalog :tagged-literals
                                             #{'example/value})
                                      "{:x #example/value {:n 1}}")))
    (is (thrown? clojure.lang.ExceptionInfo
                 (program/read-program-form catalog "#unknown/value 1"))))
  (testing "optimistic patches reject stale content"
    (let [normalized (program/normalize-program catalog program-form)
          path [:definitions :consumer :kind]
          updated (program/apply-patch
                   normalized
                   {:op :replace :path path
                    :expected-hash (canonical/sha256 :process)
                    :value :value})]
      (is (= :value (get-in updated path)))
      (is (thrown? clojure.lang.ExceptionInfo
                   (program/apply-patch normalized
                                        {:op :replace :path path
                                         :expected-hash "stale" :value :value}))))))

(deftest fixed-catalog-macros-expand-as-pure-data
  (let [macro-semantic (assoc (dissoc catalog :catalog/id) :macros
                              {'increment {:params '[x] :template '(+ x 1)}})
        macro-catalog (assoc macro-semantic :catalog/id
                             (canonical/content-id :catalog macro-semantic))
        with-macro (assoc-in program-form [:definitions :consumer :handler]
                             '(fn [n] (increment n)))
        expanded (assoc-in program-form [:definitions :consumer :handler]
                           '(fn [n] (+ n 1)))]
    (is (= (:program/id (program/normalize-program macro-catalog with-macro))
           (:program/id (program/normalize-program macro-catalog expanded))))))

(deftest normalized-program-resolves-only-catalog-symbols-and-builds-function-artifacts
  (let [source (assoc-in program-form [:definitions :consumer :handler]
                         '(fn [n] (+ n 1)))
        normalized (program/normalize-program catalog source)
        handler (get-in normalized [:definitions :consumer :handler])
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :sci)]
    (is (= '(fn [n] (clojure.core/+ n 1)) handler))
    (is (= handler (get-in build [:function-artifacts :consumer :entrypoint])))
    (is (canonical/content-id? :function
                               (get-in build [:function-artifacts :consumer
                                              :artifact/hash])))
    (is (= 2 (sandbox/invoke-artifact build :consumer [1] 1000)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not registered"
                          (program/normalize-program
                           catalog
                           (assoc-in program-form [:definitions :consumer :handler]
                                     '(fn [n] (host-function n))))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (program/normalize-program
                  catalog
                  (assoc-in program-form [:definitions :consumer :handler]
                            '(fn [n] (unregistered.ns/function n))))))
    (let [letfn-source
          (assoc-in program-form [:definitions :consumer :handler]
                    '(fn [n] (letfn [(step [x] (+ x 1))] (step n))))
          letfn-program (program/normalize-program catalog letfn-source)
          letfn-build (program/build-artifact
                       catalog (program/validate-ir catalog letfn-program) :sci)]
      (is (= 3 (sandbox/invoke-artifact letfn-build :consumer [2] 1000))))))

(deftest catalog-runtime-artifact-unifies-build-local-worker-and-recovery
  (let [semantic (-> catalog
                     (dissoc :catalog/id)
                     (assoc :symbols
                            {'catalog-inc
                             {:symbol 'cordure.runtime/increment
                              :runtime/key
                              'ca.jhuo.cordure-test/catalog-runtime-increment
                              :version 1
                              :contract {:args [:number] :returns :number}}}))
        runtime-catalog (assoc semantic :catalog/id
                               (canonical/content-id :catalog semantic))
        source (assoc-in program-form [:definitions :consumer :handler]
                         '(fn [n] (catalog-inc n)))
        normalized (program/normalize-program runtime-catalog source)
        build (program/build-artifact
               runtime-catalog (program/validate-ir runtime-catalog normalized) :sci)
        artifact (:catalog-runtime build)
        handler-key {:catalog/id (:catalog/id runtime-catalog)
                     :symbol :custom/recover :version 1}
        registry (recovery/handler-registry artifact #{handler-key})]
    (is (= 5 (sandbox/invoke-artifact build :consumer [4] 1000)))
    (is (= (:catalog/id runtime-catalog) (:catalog/id artifact)))
    (is (canonical/content-id? :catalog-runtime
                               (:catalog-runtime/id artifact)))
    (doseq [_ (range 2)]
      (let [worker (sandbox/start-worker!
                    {:classpath (System/getProperty "java.class.path")
                     :memory-mb 64 :catalog-runtime artifact})]
        (try
          (is (= {:status :ok :result 5}
                 (sandbox/eval-worker!
                  worker {:form '(cordure.runtime/increment 4)
                          :bindings {} :timeout-ms 5000
                          :catalog-runtime/id (:catalog-runtime/id artifact)})))
          (finally (sandbox/stop-worker! worker)))))
    (is (= :recovery/catalog-mismatch
           (:error/type
            (ex-data
             (try
               (recovery/validate-recovery-handler!
                registry {:catalog/id "catalog:sha256:other"
                          :handler :custom/recover :handler/version 1})
               (catch clojure.lang.ExceptionInfo e e))))))
    (is (= :recovery/handler-version
           (:error/type
            (ex-data
             (try
               (recovery/validate-recovery-handler!
                registry {:catalog/id (:catalog/id runtime-catalog)
                          :catalog-runtime/id (:catalog-runtime/id artifact)
                          :handler :custom/recover :handler/version 2})
               (catch clojure.lang.ExceptionInfo e e))))))))

(deftest catalog-identity-is-always-recomputed-and-bare-recovery-registry-is-rejected
  (let [semantic (dissoc catalog :catalog/id)
        forged (assoc semantic :catalog/id "catalog:sha256:forged")]
    (doseq [operation [program/normalize-catalog
                       catalog-runtime/runtime-artifact]]
      (is (= :catalog/id-mismatch
             (:error/type
              (ex-data
               (try (operation forged)
                    (catch clojure.lang.ExceptionInfo error error)))))))
    (is (= :recovery/runtime-artifact-required
           (:error/type
            (ex-data
             (try (recovery/handler-registry (:catalog/id catalog) #{})
                  (catch clojure.lang.ExceptionInfo error error))))))))

(deftest build-admission-recomputes-runtime-artifact-from-catalog-preimage
  (let [normalized (program/normalize-program catalog program-form)
        base-build (program/build-artifact
                    catalog (program/validate-ir catalog normalized) :sci)
        artifact-semantic
        (-> (:catalog-runtime base-build)
            (assoc :symbols
                   {'missing/runtime
                    {:alias 'missing-runtime
                     :symbol 'missing/runtime
                     :runtime/key 'definitely.missing/runtime
                     :runtime/version 1
                     :contract nil}})
            (dissoc :catalog-runtime/id))
        artifact (canonical/with-content-id
                  :catalog-runtime :catalog-runtime/id artifact-semantic)
        build-semantic (-> base-build
                           (assoc :catalog-runtime artifact)
                           (dissoc :build/id))
        build (canonical/with-content-id :build :build/id build-semantic)
        state (kernel/evolve
               (kernel/initial-state)
               {:event/type :program/registered :program normalized})]
    (is (nil? (ns-resolve 'ca.jhuo.cordure.catalog-runtime
                          'attest-trusted-build!)))
    (is (= :catalog/runtime-artifact-forged
           (:error/type
            (ex-data
             (try
               (kernel/decide state
                              {:command/type :build/register :build build})
               (catch clojure.lang.ExceptionInfo error error))))))
    (let [runtime (coordinator/trusted-coordinator (journal/memory-journal)
                                                    [catalog] bootstrap-secret)]
      (coordinator/submit-command! runtime
                                   {:command/type :program/register
                                    :program normalized}
                                   "pure-build-program")
      (is (= :catalog/runtime-artifact-forged
             (:error/type
              (ex-data
               (try
                 (coordinator/submit-command!
                  runtime {:command/type :build/register :build build}
                  "host-verified-build")
                 (catch clojure.lang.ExceptionInfo error error)))))))))

(deftest build-admission-closes-program-ir-and-catalog-identities
  (let [catalog-b-semantic (assoc (dissoc catalog :catalog/id)
                                  :catalog/revision :b)
        catalog-b (assoc catalog-b-semantic :catalog/id
                         (canonical/content-id :catalog catalog-b-semantic))
        program-a (program/normalize-program catalog program-form)
        ir-a (program/validate-ir catalog program-a)
        cross-catalog-build (program/build-artifact catalog-b ir-a :sci)
        program-c-form (assoc-in program-form [:definitions :consumer :kind]
                                 :value)
        program-c (program/normalize-program catalog program-c-form)
        ir-c (program/validate-ir catalog program-c)
        build-c-base (program/build-artifact catalog ir-c :sci)
        ir-c-build (canonical/with-content-id
                    :build :build/id
                    (-> build-c-base
                        (dissoc :build/id)
                        (assoc :program/id (:program/id program-a))))
        runtime (coordinator/trusted-coordinator (journal/memory-journal)
                                                 [catalog catalog-b]
                                                 bootstrap-secret)]
    (coordinator/submit-command! runtime {:command/type :program/register
                                          :program program-a}
                                 "closure-program-a")
    (doseq [[request-key bad-build expected-error]
            [["cross-catalog-build" cross-catalog-build :program-catalog]
             ["cross-ir-build" ir-c-build :ir/program-id]]]
      (let [before (coordinator/read-kernel-state runtime)
            offset (journal/last-offset (:journal runtime))
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :build/register :build bad-build}
                     request-key)
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :build/program-closure (:error/type (ex-data error))))
        (is (contains? (set (:errors (ex-data error))) expected-error))
        (is (= offset (journal/last-offset (:journal runtime))))
        (is (= before (coordinator/read-kernel-state runtime)))))))

(deftest duplicate-build-request-is-deduped-before-host-verification
  (let [normalized (program/normalize-program catalog program-form)
        legitimate (program/build-artifact
                    catalog (program/validate-ir catalog normalized) :sci)
        artifact (canonical/with-content-id
                  :catalog-runtime :catalog-runtime/id
                  (-> (:catalog-runtime legitimate)
                      (dissoc :catalog-runtime/id)
                      (assoc :symbols
                             {'missing/runtime
                              {:alias 'missing-runtime :symbol 'missing/runtime
                               :runtime/key 'definitely.missing/runtime
                               :runtime/version 1 :contract nil}})))
        malicious (canonical/with-content-id
                   :build :build/id
                   (-> legitimate (dissoc :build/id)
                       (assoc :catalog-runtime artifact)))
        runtime (coordinator/trusted-coordinator (journal/memory-journal)
                                                 [catalog] bootstrap-secret)]
    (coordinator/submit-command! runtime {:command/type :program/register
                                          :program normalized}
                                 "dedupe-program")
    (let [reply (coordinator/submit-command!
                 runtime {:command/type :build/register :build legitimate}
                 "dedupe-build")
          offset (journal/last-offset (:journal runtime))]
      (is (= reply
             (coordinator/submit-command!
              runtime {:command/type :build/register :build malicious}
              "dedupe-build")))
      (is (= offset (journal/last-offset (:journal runtime))))
      (is (nil? (find-ns 'definitely.missing))))))

(deftest catalog-runtime-missing-or-injected-implementation-is-rejected-early
  (let [definition {:symbol 'cordure.runtime/increment
                    :runtime/key
                    'ca.jhuo.cordure-test/catalog-runtime-increment
                    :version 1}
        semantic (-> catalog (dissoc :catalog/id)
                     (assoc :symbols {'catalog-inc definition}))
        good-catalog (assoc semantic :catalog/id
                            (canonical/content-id :catalog semantic))
        artifact (catalog-runtime/runtime-artifact good-catalog)
        other-semantic (assoc semantic :compiler/version "other")
        other-catalog (assoc other-semantic :catalog/id
                             (canonical/content-id :catalog other-semantic))
        other-artifact (catalog-runtime/runtime-artifact other-catalog)
        missing-semantic (assoc semantic :symbols
                                {'catalog-inc
                                 (assoc definition :runtime/key
                                        'missing.runtime/implementation)})
        missing-catalog (assoc missing-semantic :catalog/id
                               (canonical/content-id :catalog missing-semantic))
        source (assoc-in program-form [:definitions :consumer :handler]
                         '(fn [n] (catalog-inc n)))]
    (is (= :catalog/runtime-implementation-missing
           (:error/type
            (ex-data
             (try
               (let [normalized (program/normalize-program missing-catalog source)]
                 (program/build-artifact
                  missing-catalog (program/validate-ir missing-catalog normalized)
                  :sci))
               (catch clojure.lang.ExceptionInfo e e))))))
    (let [worker (sandbox/start-worker!
                  {:classpath (System/getProperty "java.class.path")
                   :memory-mb 64 :catalog-runtime artifact})]
      (try
        (is (= :sandbox/catalog-runtime-mismatch
               (:error/type
                (ex-data
                 (try
                   (sandbox/eval-worker!
                    worker {:form '(cordure.runtime/increment 1) :bindings {}
                            :catalog-runtime/id "catalog-runtime:sha256:forged"})
                   (catch clojure.lang.ExceptionInfo e e))))))
        (is (= :sandbox/catalog-runtime-injection
               (:error/type
                (ex-data
                 (try
                   (sandbox/eval-worker!
                    worker {:form '(cordure.runtime/increment 1) :bindings {}
                            :catalog-runtime other-artifact})
                   (catch clojure.lang.ExceptionInfo e e))))))
        (finally (sandbox/stop-worker! worker))))))

(deftest immutable-roots
  (let [store (root/memory-root-store)
        old (root/make-root :state :v1 {:counter 1})
        {:keys [previous-root next-root]}
        (root/apply-pure-step :state :v1 old
                              (fn [state _] (update state :counter inc)) nil)]
    (root/put-root! store previous-root)
    (root/put-root! store next-root)
    (is (= {:counter 1} (:root/content (root/get-root store (:root/id old)))))
    (is (= {:counter 2} (:root/content next-root)))
    (is (= [(:root/id old)] (:root/parents next-root)))
    (is (= {:counter {:before 1 :after 2}}
           (root/diff-roots old next-root)))))

(deftest root-boundaries-reject-raw-host-handles-before-hashing
  (doseq [value [(atom {:mutable true})
                 (Object.)
                 (future :result)
                 (map identity [1 2 3])
                 (transient [])
                 (byte-array 2)]]
    (let [error (try
                  (root/make-root :state :v1 {:unsafe value})
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :kernel/raw-handle (:error/type (ex-data error))))))
  (is (= :kernel/raw-handle
         (:error/type
          (ex-data
           (try
             (root/apply-pure-step :state :v1 {:safe true}
                                   (fn [_ _] (atom :unsafe)) nil)
             (catch clojure.lang.ExceptionInfo e e)))))))

(deftest root-stores-revalidate-values-at-every-boundary
  (let [memory (root/memory-root-store)
        forged {:root/type :state :root/schema :v1
                :root/content {:unsafe (atom 0)}
                :root/parents [] :root/id "root:sha256:forged"}]
    (is (= :kernel/raw-handle
           (:error/type
            (ex-data
             (try (root/put-root! memory forged)
                  (catch clojure.lang.ExceptionInfo e e))))))
    ;; Simulate corruption behind the protocol boundary and prove reads do not
    ;; trust an implementation's backing collection.
    (swap! (:roots memory) assoc (:root/id forged) forged)
    (is (= :kernel/raw-handle
           (:error/type
            (ex-data
             (try (root/get-root memory (:root/id forged))
                  (catch clojure.lang.ExceptionInfo e e))))))))

(def fold-contracts
  {:tools {:fold :unique-map :identity :tool/id :conflict :reject}
   :middleware {:fold :ordered-vector}})

(def contributions
  [{:contribution/id :search :contribution/owner :component/a
    :target :tools :value {:tool/id :search :handler :search}}
   {:contribution/id :calc :contribution/owner :component/b
    :target :tools :value {:tool/id :calc :handler :calc}}
   {:contribution/id :auth :contribution/owner :component/a
    :target :middleware :value :auth :before #{:handler}}
   {:contribution/id :handler :contribution/owner :component/b
    :target :middleware :value :handler}])

(deftest contribution-refold
  (let [full (fold/full-refold fold-contracts contributions)
        removed (fold/remove-owner full fold-contracts :component/a)
        scratch (fold/full-refold fold-contracts
                                  (remove #(= :component/a (:contribution/owner %))
                                          contributions))]
    (is (= [:auth :handler]
           (get-in full [:target-roots :middleware :root/content])))
    (is (= #{:tools :middleware} (:affected-targets removed)))
    (is (= (into {} (map (fn [[k v]] [k (:root/id v)]))
                         (:target-roots scratch))
           (into {} (map (fn [[k v]] [k (:root/id v)]))
                         (:target-roots removed))))
    (is (= #{:calc}
           (set (keys (get-in removed [:target-roots :tools :root/content])))))))

(deftest route-trie-contracts-and-lazy-boundaries-are-enforced
  (let [contracts {:routes {:fold :route-trie :path :route/path
                            :input-predicate #(vector? (:route/path %))
                            :output-predicate map?}}
        state (fold/full-refold
               contracts
               [{:contribution/id :users :contribution/owner :api
                 :target :routes :value {:route/path ["users"] :handler :users}}
                {:contribution/id :user :contribution/owner :api
                 :target :routes :value {:route/path ["users" ":id"]
                                         :handler :user}}])]
    (is (= :users (get-in state [:target-roots :routes :root/content
                                 "users" :route/value :handler])))
    (is (= :user (get-in state [:target-roots :routes :root/content
                                "users" ":id" :route/value :handler])))
    (is (thrown? clojure.lang.ExceptionInfo
                 (fold/full-refold
                  contracts [{:contribution/id :bad :contribution/owner :api
                              :target :missing :value {}}])))
    (is (thrown? clojure.lang.ExceptionInfo
                 (canonical/assert-edn! (map inc [1 2 3]) :lazy-boundary)))))

(defspec incremental-owner-removal-equals-full-refold 75
  (prop/for-all [owners (gen/vector (gen/elements [:a :b :c]) 1 30)
                 removed-owner (gen/elements [:a :b :c])]
    (let [cs (mapv (fn [n owner]
                     {:contribution/id [:tool n]
                      :contribution/owner owner
                      :target :tools
                      :value {:tool/id n}})
                   (range) owners)
          state (fold/full-refold {:tools (:tools fold-contracts)} cs)
          incremental (fold/remove-owner state {:tools (:tools fold-contracts)}
                                         removed-owner)
          full (fold/full-refold {:tools (:tools fold-contracts)}
                                 (remove #(= removed-owner (:contribution/owner %)) cs))]
      (= (get-in incremental [:target-roots :tools :root/id])
         (get-in full [:target-roots :tools :root/id])))))

(defspec incremental-built-in-folds-equal-full-refold 100
  (prop/for-all [owners (gen/vector (gen/elements [:a :b :c]) 1 30)
                 removed-owner (gen/elements [:a :b :c])]
    (let [ordered (mapv (fn [n owner]
                          {:contribution/id [:ordered n]
                           :contribution/owner owner :target :ordered
                           :value n})
                        (range) owners)
          routes (mapv (fn [n owner]
                         {:contribution/id [:route n]
                          :contribution/owner owner :target :routes
                          :value {:route/path [(str n)] :handler n}})
                       (range) owners)
          contracts {:ordered {:fold :ordered-vector}
                     :routes {:fold :route-trie}}
          all (into ordered routes)
          state (fold/full-refold contracts all)
          incremental (fold/remove-owner state contracts removed-owner)
          remaining (remove #(= removed-owner (:contribution/owner %)) all)
          full (fold/full-refold contracts remaining)]
      (= (into {} (map (fn [[id target]] [id (:root/id target)]))
               (:target-roots incremental))
         (into {} (map (fn [[id target]] [id (:root/id target)]))
               (:target-roots full))))))

(deftest incremental-unique-map-preserves-first-and-last-winner-after-removal
  (doseq [conflict [:first-wins :last-wins]]
    (let [contract {:values {:fold :unique-map :identity :id :conflict conflict}}
          values [{:contribution/id :a :contribution/owner :old :target :values
                   :value {:id :same :winner :a}}
                  {:contribution/id :b :contribution/owner :new :target :values
                   :value {:id :same :winner :b}}]
          state (fold/full-refold contract values)
          removed (fold/remove-owner state contract :old)
          scratch (fold/full-refold contract (rest values))]
      (is (= (get-in scratch [:target-roots :values :root/id])
             (get-in removed [:target-roots :values :root/id]))))))

(defn- fixture-runtime
  ([] (fixture-runtime (journal/memory-journal)))
  ([log]
  (let [normalized (program/normalize-program catalog program-form)
        ir (program/validate-ir catalog normalized)
        build (program/build-artifact catalog ir :jvm)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register :program normalized}
                                 "register-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "register-build")
    {:runtime runtime :journal log :program normalized :build build})))

(defn- stage-and-activate! [runtime build generation-id activation-id]
  (when-not (get-in (coordinator/read-kernel-state runtime) [:leases :lease/shared])
    (coordinator/submit-command!
     runtime
     {:command/type :lease/acquire
      :lease {:lease/id :lease/shared :lease/type :mock :adapter :mock
              :owner-generations #{} :fence 0}}
     "acquire-shared-lease"))
  (coordinator/submit-command!
   runtime
   {:command/type :generation/stage
    :generation {:generation/id generation-id
                 :build/id (:build/id build)
                 :activation-ids #{activation-id}
                 :lease-ids #{:lease/shared}}
    :activations [{:activation/id activation-id
                   :generation/id generation-id :kind :entrypoint}]}
   (str "stage-" generation-id))
  (coordinator/submit-command! runtime
                               {:command/type :generation/ready
                                :generation/id generation-id}
                               (str "ready-" generation-id))
  (coordinator/submit-command! runtime
                               {:command/type :generation/activate
                                :generation/id generation-id}
                               (str "activate-" generation-id)))

(defn- stage-candidate! [runtime build generation-id activation-id]
  (when-not (get-in (coordinator/read-kernel-state runtime) [:leases :lease/shared])
    (coordinator/submit-command!
     runtime
     {:command/type :lease/acquire
      :lease {:lease/id :lease/shared :lease/type :mock :adapter :mock
              :owner-generations #{} :fence 0}}
     "acquire-shared-lease"))
  (coordinator/submit-command!
   runtime
   {:command/type :generation/stage
    :generation {:generation/id generation-id :build/id (:build/id build)
                 :activation-ids #{activation-id}
                 :lease-ids #{:lease/shared}}
    :activations [{:activation/id activation-id
                   :generation/id generation-id :kind :entrypoint}]}
   (str "stage-candidate-" generation-id)))

(defn- ensure-physical-acquisition-authority!
  "Installs one ordinary production authority used by tests to model a
   Dispatcher-authenticated acquisition Receipt. It intentionally uses the
   same public Intent/Grant commands as production; only the final Receipt
   ingress is the trusted Dispatcher API."
  [runtime build]
  (when-not (get-in (coordinator/read-kernel-state runtime)
                    [:generations :physical-acquisition-bootstrap])
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :physical-acquisition-bootstrap
                           :build/id (:build/id build)
                           :activation-ids #{:physical-acquisition-activation}
                           :lease-ids #{}}
              :activations [{:activation/id :physical-acquisition-activation
                             :generation/id :physical-acquisition-bootstrap}]}
     "physical-acquisition-bootstrap:stage")
    (coordinator/submit-command!
     runtime {:command/type :generation/ready
              :generation/id :physical-acquisition-bootstrap}
     "physical-acquisition-bootstrap:ready")
    (coordinator/submit-command!
     runtime {:command/type :generation/activate
              :generation/id :physical-acquisition-bootstrap}
     "physical-acquisition-bootstrap:activate")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :physical-acquisition-bootstrap :fence])]
      (coordinator/submit-command!
       runtime {:command/type :grant/register
                :grant {:grant/id :physical-acquisition-grant
                        :generation/id :physical-acquisition-bootstrap
                        :activation/id :physical-acquisition-activation
                        :domain :production :fence fence
                        :operations #{:test/acquire}}}
       "physical-acquisition-bootstrap:grant"))))

(defn- acquire-physical-lease!
  [runtime build {:keys [lease/id external-ref depends-on adapter handler
                         recovery-key]
                  :or {adapter :mock handler :mock/release}}]
  (ensure-physical-acquisition-authority! runtime build)
  (let [state (coordinator/read-kernel-state runtime)
        fence (get-in state [:generations :physical-acquisition-bootstrap :fence])
        runtime-id (get-in build [:catalog-runtime :catalog-runtime/id])
        intent-id [:physical-acquisition id]
        operation-id [:physical-acquisition-operation id]
        intent {:intent/id intent-id :operation/id operation-id
                :generation/id :physical-acquisition-bootstrap
                :activation/id :physical-acquisition-activation
                :grant/id :physical-acquisition-grant :domain :production
                :adapter adapter :operation :test/acquire
                :idempotency-key (str "physical-acquisition:" id)
                :payload {:lease/id id} :recovery-policy :required
                :fence fence :on-unknown :manual-reconciliation}]
    (coordinator/submit-command! runtime
                                 {:command/type :intent/create :intent intent}
                                 (str "physical-acquisition:intent:" id))
    (coordinator/submit-command! runtime
                                 {:command/type :intent/dispatch
                                  :intent/id intent-id}
                                 (str "physical-acquisition:dispatch:" id))
    (let [durable-intent (get-in (coordinator/read-kernel-state runtime)
                                 [:intents intent-id])
          token {:recovery/id (canonical/content-id
                               :recovery (assoc durable-intent :status :pending))
                 :adapter adapter :handler handler :handler/version 1
                 :catalog/id (:catalog/id catalog)
                 :catalog-runtime/id runtime-id :fence fence
                 :payload {:idempotency-key (or recovery-key (name id))}}
          receipt (canonical/with-content-id
                   :receipt :receipt/id
                   {:intent/id intent-id :operation/id operation-id
                    :status :succeeded :external-ref external-ref
                    :recovery-token token})]
      (record-test-receipt!
       runtime receipt (str "physical-acquisition:receipt:" id))
      (coordinator/submit-command!
       runtime {:command/type :lease/acquire-from-receipt
                :receipt/id (:receipt/id receipt)
                :lease (cond-> {:lease/id id :lease/type :physical}
                         (seq depends-on) (assoc :depends-on (set depends-on)))}
       (str "physical-acquisition:lease:" id))
      (get-in (coordinator/read-kernel-state runtime) [:leases id]))))

(defn- record-recovery-source!
  "Creates a durable trusted Receipt/Intent source for a Recovery token without
   invoking the Adapter. Low-level Recovery tests use this instead of forged
   executable token maps."
  ([runtime generation-id activation-id adapter-id recovery-id payload]
   (record-recovery-source! runtime generation-id activation-id adapter-id
                            recovery-id payload :mock/release))
  ([runtime generation-id activation-id adapter-id recovery-id payload handler]
  (let [state (coordinator/read-kernel-state runtime)
        generation (get-in state [:generations generation-id])
        build (get-in state [:builds (:build/id generation)])
        fence (:fence generation)
        domain (if (contains? #{:candidate :ready :failed}
                              (:generation/status generation))
                 :candidate :production)
        grant-id [:recovery-source-grant recovery-id]
        intent-id [:recovery-source-intent recovery-id]
        operation-id [:recovery-source-operation recovery-id]
        token {:recovery/id recovery-id :recovery/type :release
               :adapter adapter-id
               :handler handler :handler/version 1
               :catalog/id (:catalog/id generation)
               :catalog-runtime/id
               (get-in build [:catalog-runtime :catalog-runtime/id])
               :fence fence :payload payload}
        receipt (canonical/with-content-id
                 :receipt :receipt/id
                 {:intent/id intent-id :operation/id operation-id
                  :status :succeeded :external-ref (str "test:" recovery-id)
                  :recovery-token token})]
    (coordinator/submit-command!
     runtime {:command/type :grant/register
              :grant {:grant/id grant-id :generation/id generation-id
                      :activation/id activation-id :domain domain
                      :operations #{:test/recovery-source} :fence fence}}
     (str "recovery-source-grant:" recovery-id))
    (coordinator/submit-command!
     runtime {:command/type :intent/create
              :intent {:intent/id intent-id :operation/id operation-id
                       :generation/id generation-id :activation/id activation-id
                       :grant/id grant-id :domain domain :adapter adapter-id
                       :operation :test/recovery-source
                       :idempotency-key (str "recovery-source:" recovery-id)
                       :payload {} :recovery-policy :required :fence fence}}
     (str "recovery-source-intent:" recovery-id))
    (coordinator/submit-command!
     runtime {:command/type :intent/dispatch :intent/id intent-id}
     (str "recovery-source-dispatch:" recovery-id))
    (record-test-receipt! runtime receipt
                          (str "recovery-source-receipt:" recovery-id))
    token)))

(defn- attach-test-process-parent!
  "Admits a low-level Recovery test through the same durable Process-stopping
   parent used by production. Returns the parent-bound plan."
  [runtime plan token]
  (let [recovery-id (:recovery/id plan)
        process-id [:recovery-test-parent recovery-id]
        state (coordinator/read-kernel-state runtime)
        source-receipt (some (fn [[_ receipt]]
                               (when (= token (:recovery-token receipt)) receipt))
                             (:receipts state))
        source-intent (get-in state [:intents (:intent/id source-receipt)])
        _ (when-not (and source-receipt source-intent
                         (= (:generation/id plan) (:generation/id source-intent))
                         (= (:activation/id plan) (:activation/id source-intent)))
            (throw (ex-info "Recovery token cannot establish this Process owner"
                            {:error/type :process/start-provenance
                             :process/id process-id})))
        generation (get-in state [:generations (:generation/id plan)])
        domain (if (contains? #{:candidate :ready :failed}
                              (:generation/status generation))
                 :candidate :production)
        grant-id [:recovery-test-process-grant recovery-id]
        intent-id [:recovery-test-process-intent recovery-id]
        operation-id [:recovery-test-process-operation recovery-id]
        process-intent {:intent/id intent-id :operation/id operation-id
                        :generation/id (:generation/id plan)
                        :activation/id (:activation/id plan)
                        :catalog/id (:catalog/id source-intent)
                        :grant/id grant-id :domain domain
                        :adapter (:adapter token) :operation :process/start
                        :idempotency-key (str "recovery-test-process:" recovery-id)
                        :payload {} :recovery-policy :required
                        :effect/owner {:owner/type :process :owner/id process-id}
                        :fence (:fence generation)}
        external-ref (str "test-process:" recovery-id)
        identity (test-process-identity process-intent 1)
        owned-token (assoc token
                           :handler (if (= :mock (:adapter token))
                                      :mock/release
                                      :process/terminate)
                           :handler/version 1
                           :payload {:external-ref external-ref
                                     :process/identity identity})
        receipt (canonical/with-content-id
                 :receipt :receipt/id
                 {:result/version adapter/adapter-result-version
                  :result/type :execute
                  :subject/id (adapter/intent-subject-id process-intent)
                  :intent/id intent-id :operation/id operation-id
                  :status :succeeded :external-ref external-ref
                  :result {:pid 1 :process/identity identity}
                  :recovery-token owned-token})]
    (when-not (get-in state [:processes process-id])
      (coordinator/submit-command!
       runtime {:command/type :process/register
                :process {:process/id process-id
                          :generation/id (:generation/id plan)
                          :activation/id (:activation/id plan)
                          :lease-ids (set (:lease-ids plan))
                          :root-ids #{} :adapter (:adapter token)}}
       (str "recovery-test-parent-register:" recovery-id))
      (coordinator/submit-command!
       runtime {:command/type :process/change-status
                :process/id process-id :status :starting}
       (str "recovery-test-parent-starting:" recovery-id))
      (coordinator/submit-command!
       runtime {:command/type :grant/register
                :grant {:grant/id grant-id
                        :generation/id (:generation/id plan)
                        :activation/id (:activation/id plan)
                        :domain domain :operations #{:process/start}
                        :fence (:fence generation)}}
       (str "recovery-test-parent-grant:" recovery-id))
      (coordinator/submit-command!
       runtime {:command/type :intent/create
                :intent process-intent}
       (str "recovery-test-parent-intent:" recovery-id))
      (coordinator/submit-command!
       runtime {:command/type :intent/dispatch :intent/id intent-id}
       (str "recovery-test-parent-dispatch:" recovery-id))
      (record-test-receipt!
       runtime receipt (str "recovery-test-parent-receipt:" recovery-id)))
    (let [parent-plan (assoc plan :parent
                             {:parent/type :process :parent/id process-id})
          nodes (set (concat (keys (:recovery/graph plan))
                             (mapcat seq (vals (:recovery/graph plan)))))
          tokens (into {}
                       (map-indexed
                        (fn [index node]
                          [node (if (zero? index)
                                  owned-token
                                  (get-in (coordinator/read-kernel-state runtime)
                                          [:recovery-tokens node]))]))
                       (sort-by pr-str nodes))]
      (submit-process-stop-admission!
       (trusted-dispatcher runtime {} {})
       {:command/type :process/change-status
        :process/id process-id :status :stopping
        :recovery (assoc parent-plan :recovery/tokens tokens)}
       (str "recovery-test-parent-stopping:" recovery-id)))
    (assoc plan :parent {:parent/type :process :parent/id process-id})))

(defn- finish-test-process-parent! [runtime plan]
  (let [process-id (get-in plan [:parent :parent/id])]
    (when (= :stopping (get-in (coordinator/read-kernel-state runtime)
                               [:processes process-id :status]))
      (coordinator/submit-command!
       runtime {:command/type :process/change-status
                :process/id process-id :status :stopped}
       (str "recovery-test-parent-stopped:" (:recovery/id plan))))))

(deftest privileged-intent-kinds-cannot-be-declared-through-public-create
  (doseq [[domain stage!]
          [[:production #(stage-and-activate! %1 %2 :special-g :special-a)]
           [:candidate #(stage-candidate! %1 %2 :special-g :special-a)]]]
    (let [{:keys [runtime journal build]} (fixture-runtime)
          _ (stage! runtime build)
          state (coordinator/read-kernel-state runtime)
          fence (get-in state [:generations :special-g :fence])
          grant {:grant/id :special-grant :generation/id :special-g
                 :activation/id :special-a :domain domain :fence fence
                 :operations #{:lease/release :outbox/commit
                               :outbox/compensation :recovery}}
          _ (coordinator/submit-command!
             runtime {:command/type :grant/register :grant grant}
             (str "special-grant:" (name domain)))]
      (doseq [kind kernel/special-intent-kinds]
        (let [offset (journal/last-offset journal)
              before (coordinator/read-kernel-state runtime)
              error (try
                      (coordinator/submit-command!
                       runtime
                       {:command/type :intent/create
                        :intent {:intent/id [domain kind]
                                 :intent/kind kind
                                 :grant/id :special-grant
                                 :generation/id :special-g
                                 :activation/id :special-a
                                 :domain domain :fence fence
                                 :operation kind :adapter :mock}}
                       (str "forged-special:" (name domain) ":" (name kind)))
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= :intent/special-kind-internal (:error/type (ex-data error))))
          (is (= offset (journal/last-offset journal)))
          (is (= before (coordinator/read-kernel-state runtime))))))))

(deftest shadow-physical-lease-cannot-authorize-release-effect
  (let [{:keys [runtime journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        victim-intent {:intent/id :victim :operation/id :victim-operation
                       :idempotency-key "victim" :status :pending
                       :adapter :mock :catalog/id (:catalog/id catalog)
                       :fence 0 :payload {:victim true}
                       :recovery-policy :required}
        victim-receipt (adapter/execute! boundary victim-intent)
        token (:recovery-token victim-receipt)
        offset (journal/last-offset journal)
        before (coordinator/read-kernel-state runtime)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :lease/acquire
                          :lease {:lease/id :shadow :lease/type :physical
                                  :adapter :mock
                                  :external-ref (:external-ref victim-receipt)
                                  :recovery-token token}}
                 "shadow-physical-lease")
                nil
                (catch clojure.lang.ExceptionInfo e e))]
    (is (= :lease/acquisition-receipt-required (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (= before (coordinator/read-kernel-state runtime)))
    (is (some? (adapter/inspect! boundary (:external-ref victim-receipt))))
    (is (nil? (get-in (coordinator/read-kernel-state runtime)
                      [:leases :shadow])))))

(deftest physical-lease-requires-dispatcher-recorded-acquisition-receipt
  (let [{:keys [runtime journal build]} (fixture-runtime)
        _ (ensure-physical-acquisition-authority! runtime build)
        fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations :physical-acquisition-bootstrap :fence])
        intent {:intent/id :untrusted-acquisition
                :operation/id :untrusted-acquisition-operation
                :generation/id :physical-acquisition-bootstrap
                :activation/id :physical-acquisition-activation
                :grant/id :physical-acquisition-grant :domain :production
                :adapter :mock :operation :test/acquire
                :idempotency-key "untrusted-acquisition" :payload {}
                :recovery-policy :required :fence fence
                :on-unknown :manual-reconciliation}]
    (coordinator/submit-command! runtime {:command/type :intent/create
                                          :intent intent}
                                 "untrusted-acquisition-intent")
    (coordinator/submit-command! runtime {:command/type :intent/dispatch
                                          :intent/id :untrusted-acquisition}
                                 "untrusted-acquisition-dispatch")
    (let [durable (get-in (coordinator/read-kernel-state runtime)
                          [:intents :untrusted-acquisition])
          token {:recovery/id (canonical/content-id
                               :recovery (assoc durable :status :pending))
                 :adapter :mock :handler :mock/release :handler/version 1
                 :catalog/id (:catalog/id catalog)
                 :catalog-runtime/id
                 (get-in build [:catalog-runtime :catalog-runtime/id])
                 :fence fence :payload {:idempotency-key "untrusted"}}
          receipt (canonical/with-content-id
                   :receipt :receipt/id
                   {:intent/id :untrusted-acquisition
                    :operation/id :untrusted-acquisition-operation
                    :status :succeeded :external-ref "mock:untrusted"
                    :recovery-token token})]
      (let [before (coordinator/read-kernel-state runtime)
            offset (journal/last-offset journal)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :receipt/record :receipt receipt}
                     "untrusted-acquisition-receipt")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :receipt/trusted-ingress-required
               (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (= before (coordinator/read-kernel-state runtime))))
      (record-test-receipt!
       runtime receipt "trusted-acquisition-receipt")
      (is (= :ready
             (:state
              (coordinator/submit-command!
               runtime {:command/type :lease/acquire-from-receipt
                        :receipt/id (:receipt/id receipt)
                        :lease {:lease/id :trusted-physical}}
               "trusted-physical"))))
      (is (= :receipt/trusted-ingress-required
             (:error/type
              (ex-data
               (try
                 (coordinator/submit-command!
                  runtime {:command/type :receipt/record :receipt receipt
                           :receipt/trusted-boundary? true}
                  "forged-trusted-receipt")
                 (catch clojure.lang.ExceptionInfo e e)))))))))

(deftest public-receipt-cannot-terminalize-ordinary-or-physical-release-intent
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        external-receipt
        (adapter/execute!
         boundary {:intent/id :external-victim
                   :operation/id :external-victim-operation
                   :idempotency-key "external-victim" :status :pending
                   :adapter :mock :catalog/id (:catalog/id catalog)
                   :fence 0 :payload {} :recovery-policy :required})
        _ (acquire-physical-lease!
           runtime build {:lease/id :forged-release-lease
                          :external-ref (:external-ref external-receipt)})]
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :physical-acquisition-bootstrap :fence])
          ordinary {:intent/id :forged-ordinary
                    :operation/id :forged-ordinary-operation
                    :generation/id :physical-acquisition-bootstrap
                    :activation/id :physical-acquisition-activation
                    :grant/id :physical-acquisition-grant :domain :production
                    :adapter :mock :operation :test/acquire
                    :idempotency-key "forged-ordinary" :payload {}
                    :recovery-policy :retain :fence fence}
          receipt (canonical/with-content-id
                   :receipt :receipt/id
                   {:intent/id (:intent/id ordinary)
                    :operation/id (:operation/id ordinary)
                    :status :succeeded})]
      (coordinator/submit-command! runtime
                                   {:command/type :intent/create :intent ordinary}
                                   "forged-ordinary-create")
      (let [before (coordinator/read-kernel-state runtime)
            offset (journal/last-offset journal)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :receipt/record :receipt receipt}
                     "forged-ordinary-receipt")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :receipt/trusted-ingress-required (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (= before (coordinator/read-kernel-state runtime)))
        (is (= :pending (get-in before [:intents :forged-ordinary :status])))))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :forged-release-generation
                           :build/id (:build/id build)
                           :activation-ids #{:forged-release-activation}
                           :lease-ids #{:forged-release-lease}}
              :activations [{:activation/id :forged-release-activation
                             :generation/id :forged-release-generation}]}
     "forged-release-stage")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/fail
                                  :generation/id :forged-release-generation}
                                 "forged-release-fail")
    (let [lease (get-in (coordinator/read-kernel-state runtime)
                        [:leases :forged-release-lease])
          intent (lifecycle/release-intent lease (:recovery-token lease) 1)]
      (coordinator/submit-command!
       runtime {:command/type :generation/release
                :generation/id :forged-release-generation
                :release/provenance {:source :external
                                     :admission/id "forged-release-plan"}
                :release-intents {:forged-release-lease intent}}
       "forged-release-plan")
      (let [durable (get-in (coordinator/read-kernel-state runtime)
                            [:intents (:intent/id intent)])
            forged (canonical/with-content-id
                    :receipt :receipt/id
                    {:intent/id (:intent/id durable)
                     :operation/id (:operation/id durable)
                     :status :succeeded})
            before (coordinator/read-kernel-state runtime)
            offset (journal/last-offset journal)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :receipt/record :receipt forged}
                     "forged-release-receipt")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :receipt/trusted-ingress-required (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (= before (coordinator/read-kernel-state runtime)))
        (is (= :releasing
               (get-in before [:leases :forged-release-lease :state])))
        (is (some? (adapter/inspect! boundary
                                     (:external-ref external-receipt))))))))

(deftest acquisition-receipt-consumption-survives-release-restart-and-compaction
  (let [path (.toString (Files/createTempFile
                         "cordure-acquisition-consume-once" ".journal"
                         (make-array FileAttribute 0)))
        log (journal/file-journal path)
        {:keys [runtime build]} (fixture-runtime log)
        lease (acquire-physical-lease!
               runtime build {:lease/id :consume-once-lease
                              :external-ref "mock:consume-once"})
        receipt-id (:receipt/id lease)]
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :consume-once-generation
                           :build/id (:build/id build)
                           :activation-ids #{:consume-once-activation}
                           :lease-ids #{:consume-once-lease}}
              :activations [{:activation/id :consume-once-activation
                             :generation/id :consume-once-generation}]}
     "consume-once-stage")
    (coordinator/submit-command! runtime {:command/type :generation/fail
                                          :generation/id :consume-once-generation}
                                 "consume-once-fail")
    (let [intent (lifecycle/release-intent lease (:recovery-token lease) 1)]
      (coordinator/submit-command!
       runtime {:command/type :generation/release
                :generation/id :consume-once-generation
                :release/provenance {:source :external
                                     :admission/id "consume-once-release"}
                :release-intents {:consume-once-lease intent}}
       "consume-once-release")
      (record-test-receipt!
       runtime
       (canonical/with-content-id
        :receipt :receipt/id
        {:intent/id (:intent/id intent) :operation/id (:operation/id intent)
         :status :succeeded})
       "consume-once-release-receipt")
      (coordinator/submit-command! runtime
                                   {:command/type :generation/release-finalize
                                    :generation/id :consume-once-generation}
                                   "consume-once-finalize"))
    (let [events (vec (mapcat :events (journal/read-batches log 0 nil)))]
      ;; Acquisition uses a vector Intent id while release uses a content-id
      ;; string, exercising the complete canonical EDN ordering domain.
      (is (= (equivalence/kernel-effect-observable
              (coordinator/read-kernel-state runtime))
             (equivalence/journal-effect-observable events))))
    (letfn [(replay-error [rt key]
              (try
                (coordinator/submit-command!
                 rt {:command/type :lease/acquire-from-receipt
                     :receipt/id receipt-id
                     :lease {:lease/id key :lease/type :physical}}
                 (str "consume-once-replay:" key))
                nil
                (catch clojure.lang.ExceptionInfo e e)))]
      (is (= :lease/acquisition-already-consumed
             (:error/type (ex-data (replay-error runtime :replay-live)))))
      (let [restarted (trusted-replayed-runtime (journal/file-journal path))]
        (is (= :lease/acquisition-already-consumed
               (:error/type (ex-data (replay-error restarted :replay-restart)))))
        (let [checkpoint (coordinator/create-checkpoint!
                          restarted :consume-once-checkpoint 1)]
          (journal/compact-file-journal!
           (:journal restarted) (:journal/offset (:state checkpoint))
           (constantly false))
          (let [compacted (trusted-replayed-runtime
                           (journal/file-journal path) checkpoint)]
            (is (= :lease/acquisition-already-consumed
                   (:error/type
                    (ex-data (replay-error compacted :replay-compacted)))))
            (is (= :consume-once-lease
                   (get-in (coordinator/read-kernel-state compacted)
                           [:consumed-acquisition-receipts receipt-id])))
            (is (kernel/valid-state?
                 (coordinator/read-kernel-state compacted)))))))))

(deftest generation-run-and-borrow-graph
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin :run/id :r1
                                  :entrypoint :main}
                                 "begin-r1")
    (stage-and-activate! runtime build :g2 :a2)
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :g2 (:active-generation state)))
      (is (= :g1 (get-in state [:runs :r1 :generation/id])))
      (is (= :draining (get-in state [:generations :g1 :generation/status])))
      (is (contains? (kernel/borrowers-of state :g1) [:run :r1])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"borrowers"
                          (coordinator/submit-command!
                           runtime {:command/type :generation/retain :generation/id :g1}
                           "retain-too-early")))
    (coordinator/submit-command! runtime
                                 {:command/type :run/complete :run/id :r1 :result :ok}
                                 "complete-r1")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/retain :generation/id :g1}
                                 "retain-g1")
    (is (= :retained
           (get-in (coordinator/read-kernel-state runtime)
                   [:generations :g1 :generation/status])))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest lease-owner-attach-detach-rejects-forged-ownership
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (stage-and-activate! runtime build :owner-g1 :owner-a1)
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :owner-extra :lease/type :logical :adapter :mock
                      :owner-generations #{} :fence 0}}
     "owner-extra")
    (let [before (coordinator/read-kernel-state runtime)
          offset (journal/last-offset journal)]
      (doseq [[command key]
              [[{:command/type :lease/attach-owner
                 :lease/id :owner-extra :generation/id :owner-g1}
                "owner-forged-attach"]
               [{:command/type :lease/detach-owner
                 :lease/id :lease/shared :generation/id :owner-g1}
                "owner-forged-detach"]]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (coordinator/submit-command! runtime command key))))
      (is (= offset (journal/last-offset journal)))
      (is (= before (coordinator/read-kernel-state runtime))))))

(deftest released-generation-cannot-authorize-new-production-effects
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (coordinator/submit-command!
     runtime
     {:command/type :generation/stage
      :generation {:generation/id :released-g :build/id (:build/id build)
                   :activation-ids #{:released-a} :lease-ids #{}}
      :activations [{:activation/id :released-a
                     :generation/id :released-g}]}
     "released-stage")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/ready
                                  :generation/id :released-g}
                                 "released-ready")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :released-g}
                                 "released-active")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :released-g :fence])
          grant {:grant/id :released-grant :generation/id :released-g
                 :activation/id :released-a :domain :production
                 :operations #{:mock/write} :fence fence}
          intent {:intent/id :released-intent :operation/id :released-operation
                  :generation/id :released-g :activation/id :released-a
                  :grant/id :released-grant :domain :production
                  :adapter :mock :operation :mock/write
                  :idempotency-key "released" :payload {}
                  :recovery-policy :retain :fence fence}]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "released-grant")
      (coordinator/submit-command! runtime
                                   {:command/type :generation/drain
                                    :generation/id :released-g}
                                   "released-drain")
      (release-generation-continuation!
       runtime nil :released-g {} "released-release"
       {:source :generation-drain :generation/id :released-g})
      (let [state (coordinator/read-kernel-state runtime)]
        (is (= :released (get-in state [:generations :released-g
                                        :generation/status])))
        (is (= :revoked (get-in state [:grants :released-grant :status])))
        (is (empty? (filter #(and (= :released-g (:generation/id %))
                                 (= :active (:status %)))
                            (vals (:grants state)))))
        (doseq [[command key]
                [[{:command/type :grant/register
                   :grant (assoc grant :grant/id :late-grant)} "late-grant"]
                 [{:command/type :intent/create :intent intent} "late-intent"]]]
          (let [before (coordinator/read-kernel-state runtime)
                offset (journal/last-offset journal)]
            (is (thrown? clojure.lang.ExceptionInfo
                         (coordinator/submit-command! runtime command key)))
            (is (= offset (journal/last-offset journal)))
            (is (= before (coordinator/read-kernel-state runtime)))))))))

(deftest ordinary-intent-is-atomically-protected-and-rechecked-before-effect
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :intent-g :intent-a)
    (let [state (coordinator/read-kernel-state runtime)
          fence (get-in state [:generations :intent-g :fence])
          grant {:grant/id :intent-grant :generation/id :intent-g
                 :activation/id :intent-a :domain :production
                 :operations #{:mock/write} :fence fence}
          intent {:intent/id :ordinary-intent :operation/id :ordinary-operation
                  :generation/id :intent-g :activation/id :intent-a
                  :grant/id :intent-grant :domain :production :adapter :mock
                  :operation :mock/write :idempotency-key "ordinary"
                  :payload {} :recovery-policy :retain :fence fence}]
      (coordinator/submit-command! runtime {:command/type :grant/register
                                            :grant grant} "intent-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create
                                            :intent intent} "ordinary-intent")
      (let [state (coordinator/read-kernel-state runtime)
            durable (get-in state [:intents :ordinary-intent])]
        (is (= :live (get-in state [:borrowers [:intent :ordinary-intent]
                                    :status])))
        (is (= :authorized
               (adapter/authorize-intent! state durable
                                          (get-in state [:grants :intent-grant])
                                          :recoverable fence)))
        (let [forged (-> state
                         (assoc-in [:generations :intent-g :generation/status]
                                   :released)
                         (assoc-in [:activations :intent-a :status] :released)
                         (assoc-in [:borrowers [:intent :ordinary-intent] :status]
                                   :released))]
          (is (thrown? clojure.lang.ExceptionInfo
                       (adapter/authorize-intent!
                        forged durable (get-in forged [:grants :intent-grant])
                        :recoverable fence)))
          (is (empty? @(:operations boundary))))))))

(deftest activation-revalidates-manifest-and-receipts-reject-unknown-status
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :activation-lease :lease/type :logical
                      :adapter :mock :owner-generations #{} :fence 0}}
     "activation-lease")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :activation-g :build/id (:build/id build)
                           :activation-ids #{:activation-a}
                           :lease-ids #{:activation-lease}}
              :activations [{:activation/id :activation-a
                             :generation/id :activation-g}]}
     "activation-stage")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :activation-g}
                                 "activation-ready")
    (coordinator/submit-command! runtime {:command/type :lease/health
                                          :lease/id :activation-lease
                                          :to :failed}
                                 "activation-failed")
    (let [before (coordinator/read-kernel-state runtime)
          offset (journal/last-offset journal)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :generation/activate
                             :generation/id :activation-g}
                    "activation-invalid")))
      (is (= offset (journal/last-offset journal)))
      (is (= before (coordinator/read-kernel-state runtime))))
    (stage-and-activate! runtime build :receipt-g :receipt-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :receipt-g :fence])
          grant {:grant/id :receipt-grant :generation/id :receipt-g
                 :activation/id :receipt-a :domain :production
                 :operations #{:mock/write} :fence fence}
          intent {:intent/id :receipt-intent :operation/id :receipt-operation
                  :generation/id :receipt-g :activation/id :receipt-a
                  :grant/id :receipt-grant :domain :production :adapter :mock
                  :operation :mock/write :idempotency-key "receipt"
                  :payload {} :recovery-policy :retain :fence fence}]
      (coordinator/submit-command! runtime {:command/type :grant/register
                                            :grant grant} "receipt-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create
                                            :intent intent} "receipt-intent")
      (let [receipt (canonical/with-content-id
                     :receipt :receipt/id
                     {:intent/id :receipt-intent
                      :operation/id :receipt-operation :status :banana})
            before (coordinator/read-kernel-state runtime)
            offset (journal/last-offset journal)]
        (is (thrown? clojure.lang.ExceptionInfo
                    (record-test-receipt!
                     runtime receipt "banana-receipt")))
        (is (= offset (journal/last-offset journal)))
        (is (= before (coordinator/read-kernel-state runtime)))
        (is (false? (progress/quiescent?
                     (assoc-in before [:intents :receipt-intent :status]
                               :banana))))))))

(deftest manifest-owner-closure-is-bidirectional
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :owner-closure-g :owner-closure-a)
    (let [state (coordinator/read-kernel-state runtime)
          missing-owner (update-in state [:leases :lease/shared :owner-generations]
                                   disj :owner-closure-g)
          foreign-owner (assoc-in state
                                  [:leases :lease/shared :owner-generations]
                                  #{:owner-closure-g :foreign-generation})]
      (is (some #(= :generation/lease-owner-closure (:invariant %))
                (kernel/invariant-errors missing-owner)))
      (is (some #(= :lease/generation-owner-closure (:invariant %))
                (kernel/invariant-errors foreign-owner))))))

(deftest activate-rejects-a-process-that-stopped-after-ready
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :process-g :build/id (:build/id build)
                           :activation-ids #{:process-a} :lease-ids #{}
                           :process-ids #{:process-p}}
              :activations [{:activation/id :process-a
                             :generation/id :process-g}]}
     "process-stage")
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :process-p :generation/id :process-g
                        :activation/id :process-a :lease-ids #{} :root-ids #{}}}
     "process-register")
    (doseq [[status key] [[:starting "starting"] [:running "running"]]]
      (coordinator/submit-command! runtime {:command/type :process/change-status
                                            :process/id :process-p :status status}
                                   (str "process-" key)))
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :process-g}
                                 "process-ready")
    (doseq [[status key] [[:draining "draining"] [:stopping "stopping"]
                          [:stopped "stopped"]]]
      (coordinator/submit-command! runtime {:command/type :process/change-status
                                            :process/id :process-p :status status}
                                   (str "process-" key)))
    (let [before (coordinator/read-kernel-state runtime)
          offset (journal/last-offset journal)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :generation/activate
                             :generation/id :process-g}
                    "process-activate-invalid")))
      (is (= offset (journal/last-offset journal)))
      (is (= before (coordinator/read-kernel-state runtime))))))

(deftest broker-request-rechecks-failed-provider-before-admission
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :broker-provider :lease/type :provider
                      :contract/id :service/v1 :adapter :mock
                      :owner-generations #{} :fence 0}}
     "broker-provider")
    (provider/record-readiness!
     runtime (provider/readiness-receipt :broker-provider :service/v1
                                         {:health :passing})
     "broker-readiness")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :broker-g :build/id (:build/id build)
                           :activation-ids #{:broker-a}
                           :lease-ids #{:broker-provider}}
              :activations [{:activation/id :broker-a
                             :generation/id :broker-g}]}
     "broker-stage")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :broker-g}
                                 "broker-ready")
    (let [route-root (provider/broker-root
                      {:service {:lease/id :broker-provider}})]
      (coordinator/submit-command!
       runtime {:command/type :broker/publish-route :broker/id :broker
                :expected-revision/id nil
                :route {:root/id (:root/id route-root)
                        :generation/id :broker-g :activation/id :broker-a
                        :lease-ids #{:broker-provider}
                        :routes (:root/content route-root)}}
       "broker-route"))
    (coordinator/submit-command! runtime {:command/type :lease/health
                                          :lease/id :broker-provider :to :failed}
                                 "broker-provider-failed")
    (let [before (coordinator/read-kernel-state runtime)
          offset (journal/last-offset journal)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :broker/request-begin
                             :broker/id :broker :request/id :late-request
                             :lease/id :broker-provider}
                    "late-broker-request")))
      (is (= offset (journal/last-offset journal)))
      (is (= before (coordinator/read-kernel-state runtime))))))

(deftest broker-publication-recomputes-content-root-and-pins-fence
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :route/content-lease :lease/type :logical
                      :adapter :mock :owner-generations #{} :fence 0}}
     "route-content-lease")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :route-content-g
                           :build/id (:build/id build)
                           :activation-ids #{:route-content-a}
                           :lease-ids #{:route/content-lease}}
              :activations [{:activation/id :route-content-a
                             :generation/id :route-content-g}]}
     "route-content-stage")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/ready
                                  :generation/id :route-content-g}
                                 "route-content-ready")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :route-content-g}
                                 "route-content-active")
    (let [routes {:service {:lease/id :route/content-lease}}
          route-root (provider/broker-root routes)
          fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :route-content-g :fence])
          base-route {:root/id (:root/id route-root)
                      :generation/id :route-content-g
                      :activation/id :route-content-a
                      :lease-ids #{:route/content-lease}
                      :routes routes}
          offset (journal/last-offset journal)]
      (doseq [forged [(assoc base-route :root/id "root:sha256:constant")
                      (assoc base-route :fence (dec fence))
                      (assoc base-route :root/type :forged/type)
                      (assoc base-route :routes
                             {:other {:lease/id :route/content-lease}})]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (coordinator/submit-command!
                      runtime {:command/type :broker/publish-route
                               :broker/id :content-broker
                               :expected-revision/id nil
                               :route forged}
                      (str "forged-route:" (hash forged)))))
        (is (= offset (journal/last-offset journal))))
      (coordinator/submit-command!
       runtime {:command/type :broker/publish-route
                :broker/id :content-broker :expected-revision/id nil
                :route base-route}
       "valid-content-route")
      (let [stored (get-in (coordinator/read-kernel-state runtime)
                           [:broker-routes :content-broker])]
        (is (= (:root/id route-root) (:root/id stored)))
        (is (= :broker/routes (:root/type stored)))
        (is (= :broker/v1 (:root/schema stored)))
        (is (= routes (:root/content stored)))
        (is (= fence (:fence stored)))
        (is (= (:catalog/id catalog) (:catalog/id stored)))
        (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))))

(deftest broker-authority-aba-conflicts-on-stale-revision
  (let [{:keys [runtime journal build]} (fixture-runtime)
        routes {:service {:lease/id :lease/shared :weight 1}}
        root-id (canonical/content-id
                 :root {:root/type :broker/routes
                        :root/schema :broker/v1
                        :root/content (canonical/canonical-value routes)})]
    (stage-and-activate! runtime build :route-g1 :route-a1)
    (let [first-reply
          (coordinator/submit-command!
           runtime {:command/type :broker/publish-route :broker/id :aba-broker
                    :expected-revision/id nil
                    :route {:generation/id :route-g1
                            :activation/id :route-a1 :routes routes}}
           "aba-route-g1")
          first-revision (:route/revision-id first-reply)]
      (stage-and-activate! runtime build :route-g2 :route-a2)
      (let [second-reply
            (coordinator/submit-command!
             runtime {:command/type :broker/publish-route :broker/id :aba-broker
                      :expected-revision/id first-revision
                      :route {:generation/id :route-g2
                              :activation/id :route-a2 :routes routes}}
             "aba-route-g2")
            second-revision (:route/revision-id second-reply)
            before (coordinator/read-kernel-state runtime)
            offset (journal/last-offset journal)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :broker/publish-route
                              :broker/id :aba-broker
                              :expected-revision/id first-revision
                              :route {:generation/id :route-g1
                                      :activation/id :route-a1
                                      :routes (assoc-in routes
                                                        [:service :weight] 2)}}
                     "aba-stale-writer")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= root-id (:root/id first-reply)))
        (is (= root-id (:root/id second-reply)))
        (is (not= first-revision second-revision))
        (is (= :broker/revision-conflict (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (= before (coordinator/read-kernel-state runtime)))
        (is (= :route-g2
               (get-in before [:broker-routes :aba-broker :generation/id])))
        (is (kernel/valid-state? before))))))

(deftest broker-route-deletion-preserves-revision-tombstone
  (let [{:keys [runtime journal build]} (fixture-runtime)
        routes {:service {:lease/id :ready-route-lease :weight 1}}]
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :ready-route-lease :lease/type :logical
                      :adapter :mock :owner-generations #{}}}
     "ready-route-lease")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :ready-route-generation
                           :build/id (:build/id build)
                           :activation-ids #{:ready-route-activation}
                           :lease-ids #{:ready-route-lease}}
              :activations [{:activation/id :ready-route-activation
                             :generation/id :ready-route-generation}]}
     "ready-route-stage")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :ready-route-generation}
                                 "ready-route-ready")
    (let [first (coordinator/submit-command!
                 runtime {:command/type :broker/publish-route
                          :broker/id :ready-route-broker
                          :expected-revision/id nil
                          :route {:generation/id :ready-route-generation
                                  :activation/id :ready-route-activation
                                  :routes routes}}
                 "ready-route-publish")
          first-revision (:route/revision-id first)]
      (coordinator/submit-command! runtime {:command/type :generation/activate
                                            :generation/id :ready-route-generation}
                                   "ready-route-activate")
      (let [deleted-state (coordinator/read-kernel-state runtime)
            tombstone (get-in deleted-state
                              [:broker-revision-heads :ready-route-broker])
            offset (journal/last-offset journal)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :broker/publish-route
                              :broker/id :ready-route-broker
                              :expected-revision/id nil
                              :route {:generation/id :ready-route-generation
                                      :activation/id :ready-route-activation
                                      :routes (assoc-in routes
                                                        [:service :weight] 999)}}
                     "ready-route-stale-nil")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (nil? (get-in deleted-state
                          [:broker-routes :ready-route-broker])))
        (is (not= first-revision tombstone))
        (is (= :delete
               (get-in deleted-state
                       [:broker-revision-history tombstone :revision/type])))
        (is (= first-revision
               (get-in deleted-state
                       [:broker-revision-history tombstone
                        :previous-revision/id])))
        (is (= :broker/revision-conflict (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (= deleted-state (coordinator/read-kernel-state runtime)))
        (coordinator/close-coordinator! runtime)
        (let [restarted (coordinator/trusted-coordinator
                         journal [catalog] bootstrap-secret)
              reply (coordinator/submit-command!
                     restarted {:command/type :broker/publish-route
                                :broker/id :ready-route-broker
                                :expected-revision/id tombstone
                                :route {:generation/id :ready-route-generation
                                        :activation/id :ready-route-activation
                                        :routes routes}}
                     "ready-route-republish")]
          (is (not= tombstone (:route/revision-id reply)))
          (let [published-revision (:route/revision-id reply)
                deleted (provider/delete-durable-route!
                         restarted :ready-route-broker :test/delete
                         "ready-route-explicit-delete")
                delete-revision (:route/revision-id deleted)
                stale-error
                (try
                  (coordinator/submit-command!
                   restarted {:command/type :broker/publish-route
                              :broker/id :ready-route-broker
                              :expected-revision/id tombstone
                              :route {:generation/id :ready-route-generation
                                      :activation/id :ready-route-activation
                                      :routes routes}}
                   "ready-route-stale-pre-delete")
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
            (is (not= published-revision delete-revision))
            (is (= published-revision
                   (get-in (coordinator/read-kernel-state restarted)
                           [:broker-revision-history delete-revision
                            :previous-revision/id])))
            (is (= :broker/revision-conflict
                   (:error/type (ex-data stale-error)))))
          (is (kernel/valid-state?
               (coordinator/read-kernel-state restarted))))))))

(deftest transition-resume-and-fast-rollback-preserve-history
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (lifecycle/stage-generation!
     runtime {:generation/id :g2 :build/id (:build/id build)
              :activation-ids #{:a2} :lease-ids #{:lease/shared}}
     [{:activation/id :a2 :generation/id :g2 :kind :entrypoint}] "resume-g2")
    (lifecycle/plan-transition!
     runtime {:transition/id :cutover-tx :transition/type :generation/build
              :base-generation :g1 :candidate-generation :g2}
     "plan-cutover")
    (lifecycle/start-transition! runtime :cutover-tx "start-cutover")
    (lifecycle/mark-transition-ready! runtime :cutover-tx "ready-cutover")
    (coordinator/submit-command! runtime {:command/type :transition/change-status
                                          :transition/id :cutover-tx
                                          :status :committing}
                                 "committing-cutover")
    (lifecycle/cutover! runtime :g2 :cutover-tx "durable-cutover")
    ;; Crash before transition/committed; replay sees G2 active and resumes terminal event.
    (coordinator/close-coordinator! runtime)
    (let [restarted (coordinator/trusted-coordinator
                     journal [catalog] bootstrap-secret)]
      (is (= :committed (:status (lifecycle/resume-transition!
                                  restarted :cutover-tx "resume-cutover"))))
      (coordinator/submit-command! restarted {:command/type :generation/retain
                                              :generation/id :g1}
                                   "retain-for-rollback")
      (lifecycle/cutover! restarted :g1 nil "fast-rollback")
      (let [state (coordinator/read-kernel-state restarted)]
        (is (= :g1 (:active-generation state)))
        (is (= :draining (get-in state [:generations :g2 :generation/status])))
        (is (= :committed (get-in state [:transitions :cutover-tx :status])))
        (is (= 2 (count (:generations state))))
        (is (kernel/valid-state? state))))))

(deftest child-runs-commands-and-streams-pin-generation
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin :run/id :parent}
                                 "begin-parent")
    (stage-and-activate! runtime build :g2 :a2)
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin :run/id :child
                                  :parent :parent}
                                 "begin-child")
    (coordinator/submit-command!
     runtime {:command/type :command/issue :run/id :parent
              :command {:command/id :cmd :command/type :mock
                        :lease-ids #{:lease/shared}}}
     "issue-command")
    (coordinator/submit-command!
     runtime {:command/type :stream/open :run/id :parent
              :stream {:stream/id :stream :lease-ids #{:lease/shared}}}
     "open-stream")
    (coordinator/submit-command! runtime
                                 {:command/type :run/complete :run/id :parent}
                                 "complete-parent")
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :g1 (get-in state [:runs :child :generation/id])))
      (is (= #{[:run :child] [:command :cmd] [:stream :stream]}
             (kernel/borrowers-of state :g1))))
    (coordinator/submit-command! runtime
                                 {:command/type :command/complete :command/id :cmd}
                                 "complete-command")
    (coordinator/submit-command! runtime
                                 {:command/type :stream/close :stream/id :stream}
                                 "close-stream")
    (coordinator/submit-command! runtime
                                 {:command/type :run/complete :run/id :child}
                                 "complete-child")
    (is (empty? (kernel/borrowers-of (coordinator/read-kernel-state runtime) :g1)))))

(deftest journal-replay-and-idempotency
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (let [reply (coordinator/submit-command! runtime
                                             {:command/type :run/begin :run/id :r1}
                                             "same-request")]
      (is (= reply
             (coordinator/submit-command! runtime
                                          {:command/type :run/begin :run/id :different-id}
                                          "same-request"))))
    (let [restored (coordinator/coordinator journal)]
      (is (= (dissoc (coordinator/read-kernel-state runtime) :kernel/root)
             (dissoc (coordinator/read-kernel-state restored) :kernel/root)))
      (is (= (:kernel/root (coordinator/read-kernel-state runtime))
             (:kernel/root (coordinator/read-kernel-state restored)))))))

(deftest checkpoint-replays-only-the-journal-tail
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (let [checkpoint (coordinator/create-checkpoint!
                      runtime :checkpoint-1 10)]
      (coordinator/submit-command! runtime
                                   {:command/type :run/begin :run/id :after-checkpoint}
                                   "after-checkpoint")
      (let [restored (coordinator/coordinator journal checkpoint)]
        (is (= (coordinator/read-kernel-state runtime)
               (coordinator/read-kernel-state restored)))
        (is (kernel/valid-state? (coordinator/read-kernel-state restored)))))))

(deftest file-journal-survives-reopen
  (let [path (.toString (Files/createTempFile "cordure-journal" ".edn"
                                               (make-array java.nio.file.attribute.FileAttribute 0)))
        first-store (journal/file-journal path)
        events [{:event/type :audit/recorded :event/id :test-event
                 :event/schema 1 :record {:audit/type :test/journal}}]
        batch (test-journal-batch :request-1 0 events :ok)]
    (is (= :appended (:status (journal/append-batch! first-store batch))))
    (let [reopened (journal/file-journal path)]
      (is (= 2 (journal/last-offset reopened)))
      (is (= :ok (:reply (journal/batch-by-request reopened :request-1)))))))

(deftest durable-intent-and-adapter-contract
  (let [{:keys [runtime build]} (fixture-runtime)
        mock (adapter/mock-adapter)
        grant-base {:grant/id :grant-1 :generation/id :g1 :activation/id :a1
                    :domain :candidate :operations #{:test/effect}}]
    (stage-candidate! runtime build :g1 :a1)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1 :fence])
          grant (assoc grant-base :fence fence)]
      (coordinator/submit-command! runtime
                                 {:command/type :grant/register :grant grant}
                                 "grant")
      (let [intent {:intent/id :intent-1 :operation/id :operation-1
                  :generation/id :g1 :activation/id :a1 :grant/id :grant-1
                  :domain :candidate :adapter :process :operation :test/effect
                  :idempotency-key "operation-1" :payload {:cmd ["worker"]}
                  :recovery-policy :required :fence fence}]
      (coordinator/submit-command! runtime
                                   {:command/type :intent/create :intent intent}
                                   "intent")
      (let [durable-intent (get-in (coordinator/read-kernel-state runtime)
                                   [:intents :intent-1])
            active-grant (get-in (coordinator/read-kernel-state runtime)
                                 [:grants :grant-1])
            adapter-receipt (adapter/execute! mock durable-intent)
            receipt (canonical/with-content-id
                     :receipt :receipt/id
                     (-> adapter-receipt
                         (dissoc :receipt/id)
                         (update :recovery-token
                                 assoc :catalog-runtime/id
                                 (get-in build [:catalog-runtime
                                                :catalog-runtime/id]))))]
        (is (= :authorized
               (adapter/authorize-intent!
                (coordinator/read-kernel-state runtime)
                durable-intent active-grant :ephemeral fence)))
        (is (= adapter-receipt
               (:receipt (adapter/reconcile! mock durable-intent))))
        (record-test-receipt! runtime receipt "receipt")
        (is (= :succeeded
               (get-in (coordinator/read-kernel-state runtime)
                       [:intents :intent-1 :status])))
        (lifecycle/acquire-lease-from-receipt!
         runtime {:lease/id :receipt-backed :lease/type :mock
                  :owner-generations #{} :fence fence}
         (:receipt/id receipt) "receipt-backed-lease")
        (is (= (:recovery-token receipt)
               (get-in (coordinator/read-kernel-state runtime)
                       [:leases :receipt-backed :recovery-token])))
        (is (= (get-in build [:catalog-runtime :catalog-runtime/id])
               (get-in receipt [:recovery-token :catalog-runtime/id])))
        (is (= :recovered
               (:recovery/status
                (adapter/recover! mock (:recovery-token receipt))))))))))

(deftest capability-mediation-and-no-raw-handle
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin :run/id :run}
                                 "begin-for-handle-test")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-EDN host handle"
                          (coordinator/submit-command!
                           runtime
                           {:command/type :command/issue :run/id :run
                            :command {:command/id :unsafe :command/type :mock
                                      :payload {:handle (Object.)}}}
                           "unsafe-command")))
    (is (= :adapter/kernel-state-required
           (:error/type
            (ex-data
             (try
               (adapter/authorize-intent!
                {:status :pending} {:status :active} :emission 3)
               (catch clojure.lang.ExceptionInfo e e))))))))

(deftest paper-reference-withdrawal-order
  (let [context (-> (paper/empty-context)
                    (paper/add-component {:component/id :provider
                                          :provides {:db :connection}})
                    (paper/add-component {:component/id :consumer
                                          :requires #{:db}})
                    paper/quiesce
                    (paper/remove-component :provider))
        events (:log context)
        consumer-teardown (.indexOf events
                                    [:teardown :consumer
                                     {:db [:provider :connection]}])
        provider-teardown (.indexOf events [:teardown :provider {}])]
    (is (<= 0 consumer-teardown))
    (is (< consumer-teardown provider-teardown))
    (is (= :inactive (get-in context [:components :consumer :status])))))

(deftest workspace-dispatch-reconcile-and-recovery
  (let [{:keys [runtime build]} (fixture-runtime)
        workspace (workspace-adapter/workspace-adapter)
        old-root (workspace-adapter/initialize-workspace! workspace :candidate
                                                          {"a.clj" "old"})]
    (stage-candidate! runtime build :g1 :a1)
    (let [fence (get-in (coordinator/read-kernel-state runtime) [:generations :g1 :fence])
          grant {:grant/id :workspace-grant :generation/id :g1 :activation/id :a1
                 :domain :candidate :operations #{:workspace/write} :fence fence}
          intent {:intent/id :workspace-intent :operation/id :workspace-operation
                  :generation/id :g1 :activation/id :a1 :grant/id :workspace-grant
                  :domain :candidate :adapter :workspace :operation :workspace/write
                  :idempotency-key "workspace-write" :fence fence
                  :payload {:workspace :candidate :path ["a.clj"] :value "new"}
                  :recovery-policy :required}
          dispatch (trusted-dispatcher runtime {:workspace workspace}
                                                  {[:workspace :workspace/write]
                                                   :recoverable})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "workspace-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create :intent intent}
                                   "workspace-intent")
      (let [receipt (dispatcher/dispatch-intent! dispatch :workspace-intent)
            token (:recovery-token receipt)
            reconciled (:receipt (adapter/reconcile! workspace intent))]
        (is (= "new" (get-in (adapter/inspect! workspace (:external-ref receipt))
                             [:observation :value :root/content "a.clj"])))
        (is (= (select-keys receipt
                            [:intent/id :operation/id :status
                             :external-ref :result])
               (select-keys reconciled
                            [:intent/id :operation/id :status
                             :external-ref :result])))
        (is (= (dissoc token :catalog-runtime/id)
               (:recovery-token reconciled)))
        (is (= (get-in build [:catalog-runtime :catalog-runtime/id])
               (:catalog-runtime/id token)))
        (is (= [:callback :connection :process]
               (recovery/recovery-order
                {:callback #{:connection} :connection #{:process} :process #{}})))
        (is (= :recovered
               (:recovery/status (adapter/recover! workspace token))))
        (is (= old-root (workspace-adapter/workspace-root workspace :candidate)))))))

(deftest workspace-head-manifest-survives-adapter-restart
  (let [directory (Files/createTempDirectory "cordure-workspace"
                                              (make-array FileAttribute 0))
        root-dir (.resolve directory "roots")
        blob-dir (.resolve directory "blobs")
        head-dir (.resolve directory "heads")
        first-adapter (workspace-adapter/workspace-adapter
                       (root/file-root-store (.toString root-dir))
                       (root/file-blob-store (.toString blob-dir))
                       (.toString head-dir))
        root-id (workspace-adapter/initialize-workspace!
                 first-adapter :durable {"main.clj" "(identity :ok)"})
        restarted (workspace-adapter/workspace-adapter
                   (root/file-root-store (.toString root-dir))
                   (root/file-blob-store (.toString blob-dir))
                   (.toString head-dir))]
    (is (= root-id (workspace-adapter/workspace-root restarted :durable)))
    (is (= {"main.clj" "(identity :ok)"}
           (get-in (adapter/inspect! restarted root-id)
                   [:observation :value :root/content])))))

(deftest physical-lease-release-is-intent-receipt-closed
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        dispatch (trusted-dispatcher runtime {:mock boundary} {})
        lease (acquire-physical-lease!
               runtime build {:lease/id :physical
                              :external-ref "mock:physical-resource"})
        token (:recovery-token lease)]
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :physical-generation
                           :build/id (:build/id build)
                           :activation-ids #{:physical-activation}
                           :lease-ids #{:physical}}
              :activations [{:activation/id :physical-activation
                             :generation/id :physical-generation
                             :kind :entrypoint}]}
     "physical-stage")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/ready
                                  :generation/id :physical-generation}
                                 "physical-ready")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :physical-generation}
                                 "physical-active")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/drain
                                  :generation/id :physical-generation
                                  :reason :test}
                                 "physical-drain")
    (let [result (release-generation-continuation!
                  runtime dispatch :physical-generation {:physical token}
                  "physical-release"
                  {:source :generation-drain
                   :generation/id :physical-generation})
          state (coordinator/read-kernel-state runtime)
          intent-id (get-in state [:leases :physical :release-intent/id])]
      (is (= #{:physical} (:released result)))
      (is (= :released (get-in state [:leases :physical :state])))
      (is (= :succeeded (get-in state [:intents intent-id :status])))
      (is (get-in state [:leases :physical :release-receipt/id])))))

(deftest generation-release-plan-is-atomic-and-supervisor-resumes-it
  (let [{:keys [runtime journal build]} (fixture-runtime)
        lease (acquire-physical-lease!
               runtime build {:lease/id :durable-generation-lease
                              :external-ref "mock:durable-generation-resource"})
        token (:recovery-token lease)]
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :durable-release-g
                           :build/id (:build/id build)
                           :activation-ids #{:durable-release-a}
                           :lease-ids #{:durable-generation-lease}}
              :activations [{:activation/id :durable-release-a
                             :generation/id :durable-release-g}]}
     "durable-release-stage")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :durable-release-g}
                                 "durable-release-ready")
    (coordinator/submit-command! runtime {:command/type :generation/activate
                                          :generation/id :durable-release-g}
                                 "durable-release-active")
    (coordinator/submit-command! runtime {:command/type :generation/drain
                                          :generation/id :durable-release-g}
                                 "durable-release-drain")
    (let [intent (lifecycle/release-intent lease token 1)]
      (submit-internal-generation-release!
       runtime {:command/type :generation/release
                :generation/id :durable-release-g
                :release/provenance {:source :generation-drain
                                     :generation/id :durable-release-g}
                :release-intents {:durable-generation-lease intent}}
       "durable-release-plan"))
    (let [planned (coordinator/read-kernel-state runtime)]
      (is (= :release-planned
             (get-in planned [:generations :durable-release-g
                              :generation/status])))
      (is (= #{:durable-release-g}
             (get-in planned [:leases :durable-generation-lease
                              :owner-generations])))
      (is (= :pending
             (get-in planned [:intents
                              (get-in planned [:leases :durable-generation-lease
                                               :release-intent/id])
                              :status])))
      (is (= :live
             (get-in planned [:borrowers [:generation-release :durable-release-g]
                              :status]))))
    (coordinator/close-coordinator! runtime)
    (let [restarted (coordinator/trusted-coordinator
                     journal [catalog] bootstrap-secret)
          boundary (adapter/mock-adapter)
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:mock boundary} :policies {}
                   :bootstrap-secret bootstrap-secret})
          final-state (coordinator/read-kernel-state restarted)]
      (is (empty? (:errors report)))
      (is (= :released (get-in final-state [:generations :durable-release-g
                                            :generation/status])))
      (is (= :released (get-in final-state [:leases :durable-generation-lease
                                            :state])))
      (is (empty? (get-in final-state [:leases :durable-generation-lease
                                       :owner-generations])))
      (is (= :released
             (get-in final-state
                     [:borrowers [:generation-release :durable-release-g]
                      :status])))
      (is (kernel/valid-state? final-state)))))

(deftest production-progress-gate-admits-physical-generation-release
  (let [log (journal/memory-journal)
        runtime (:runtime (supervisor/start-runtime!
                           {:journal log :adapters {} :policies {}
                            :bootstrap-secret bootstrap-secret
                            :trusted-catalogs [catalog]}))
        normalized (program/normalize-program catalog program-form)
        build (program/build-artifact
               catalog (program/validate-ir catalog normalized) :jvm)
        _ (coordinator/submit-command! runtime {:command/type :program/register
                                                :program normalized}
                                       "gate-program")
        _ (coordinator/submit-command! runtime {:command/type :build/register
                                                :build build}
                                       "gate-build")
        lease (acquire-physical-lease!
               runtime build {:lease/id :gate-physical
                              :external-ref "mock:gate-physical"})]
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :gate-virtual :lease/type :logical
                      :adapter :mock}}
     "gate-virtual")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :gate-generation
                           :build/id (:build/id build)
                           :activation-ids #{:gate-activation}
                           :lease-ids #{:gate-physical :gate-virtual}}
              :activations [{:activation/id :gate-activation
                             :generation/id :gate-generation}]}
     "gate-stage")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :gate-generation}
                                 "gate-ready")
    (coordinator/submit-command! runtime {:command/type :generation/activate
                                          :generation/id :gate-generation}
                                 "gate-active")
    (coordinator/submit-command! runtime {:command/type :generation/drain
                                          :generation/id :gate-generation}
                                 "gate-drain")
    (let [before (progress/ranking-tuple
                  (coordinator/read-kernel-state runtime))]
      (submit-internal-generation-release!
       runtime {:command/type :generation/release
                :generation/id :gate-generation
                :release/provenance {:source :generation-drain
                                     :generation/id :gate-generation}
                :release-intents
                {:gate-physical (lifecycle/release-intent
                                 lease (:recovery-token lease) 1)}}
       "gate-release-plan")
      (let [state (coordinator/read-kernel-state runtime)]
        (is (neg? (compare (progress/ranking-tuple state) before)))
        (is (empty? (progress/progress-errors state)))
        (is (= :pending
               (get-in state [:intents
                              (get-in state [:leases :gate-physical
                                             :release-intent/id])
                              :status])))))))

(deftest production-default-manual-release-retry-is-admitted-and-decreases-ranking
  (let [log (journal/memory-journal)
        runtime (:runtime (supervisor/start-runtime!
                           {:journal log :adapters {} :policies {}
                            :bootstrap-secret bootstrap-secret
                            :trusted-catalogs [catalog]}))
        normalized (program/normalize-program catalog program-form)
        build (program/build-artifact
               catalog (program/validate-ir catalog normalized) :jvm)]
    (coordinator/submit-command! runtime {:command/type :program/register
                                          :program normalized}
                                 "retry-gate-program")
    (coordinator/submit-command! runtime {:command/type :build/register
                                          :build build}
                                 "retry-gate-build")
    (let [lease (acquire-physical-lease!
                 runtime build {:lease/id :retry-gate-lease
                                :external-ref "mock:retry-gate"})]
      (coordinator/submit-command!
       runtime {:command/type :generation/stage
                :generation {:generation/id :retry-gate-generation
                             :build/id (:build/id build)
                             :activation-ids #{:retry-gate-activation}
                             :lease-ids #{:retry-gate-lease}}
                :activations [{:activation/id :retry-gate-activation
                               :generation/id :retry-gate-generation}]}
       "retry-gate-stage")
      (coordinator/submit-command! runtime {:command/type :generation/fail
                                            :generation/id :retry-gate-generation}
                                   "retry-gate-fail")
      (let [initial-intent
            (lifecycle/release-intent lease (:recovery-token lease) 1)]
        (coordinator/submit-command!
         runtime {:command/type :generation/release
                  :generation/id :retry-gate-generation
                  :release/provenance {:source :external
                                       :admission/id "retry-gate-release"}
                  :release-intents {:retry-gate-lease initial-intent}}
         "retry-gate-release")
        (record-test-receipt!
         runtime
         (canonical/with-content-id
          :receipt :receipt/id
          {:intent/id (:intent/id initial-intent)
           :operation/id (:operation/id initial-intent)
           :status :failed :error {:reason :retry-test}})
         "retry-gate-failed-receipt"))
      (let [before-state (coordinator/read-kernel-state runtime)
            before (progress/ranking-tuple before-state)
            reply (coordinator/submit-command!
                   runtime {:command/type :generation/release-resolve
                            :generation/id :retry-gate-generation
                            :action :retry :operator/id :test/operator
                            :evidence {:ticket :retry/default}
                            :release-intents
                            {:retry-gate-lease
                             {:intent/id :retry-gate-intent-2}}}
                   "retry-gate-retry")
            after-state (coordinator/read-kernel-state runtime)
            after (progress/ranking-tuple after-state)
            retry-intent (get-in after-state [:intents :retry-gate-intent-2])]
        (is (= :release-planned (:status reply)))
        (is (neg? (compare after before)))
        (is (= 2 (:attempt retry-intent)))
        (is (= 2 (:retry/max retry-intent)))
        (is (= :manual-reconciliation (:on-unknown retry-intent)))
        (is (empty? (progress/progress-errors after-state)))
        (record-test-receipt!
         runtime
         (canonical/with-content-id
          :receipt :receipt/id
          {:intent/id :retry-gate-intent-2
           :operation/id (:operation/id retry-intent)
           :status :failed :error {:reason :retry-exhausted}})
         "retry-gate-failed-receipt-2")
        (let [manual-state (coordinator/read-kernel-state runtime)
              restarted (:runtime
                         (supervisor/start-runtime!
                          {:journal log :adapters {} :policies {}
                           :bootstrap-secret bootstrap-secret
                           :trusted-catalogs [catalog]}))
              restarted-state (coordinator/read-kernel-state restarted)
              offset (journal/last-offset log)
              error (try
                      (coordinator/submit-command!
                       restarted {:command/type :generation/release-resolve
                                  :generation/id :retry-gate-generation
                                  :action :retry :operator/id :test/operator
                                  :evidence {:ticket :retry/exhausted}
                                  :release-intents
                                  {:retry-gate-lease
                                   {:intent/id :retry-gate-intent-3}}}
                       "retry-gate-retry-exhausted")
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= 0 (get-in manual-state
                           [:generation-releases :retry-gate-generation
                            :retry/remaining])))
          (is (= (select-keys
                  (get-in manual-state
                          [:generation-releases :retry-gate-generation])
                  [:attempt :retry/max :retry/remaining])
                 (select-keys
                  (get-in restarted-state
                          [:generation-releases :retry-gate-generation])
                  [:attempt :retry/max :retry/remaining])))
          (is (= :generation/release-retry-exhausted
                 (:error/type (ex-data error))))
          (is (= offset (journal/last-offset log)))
          (is (= restarted-state
                 (coordinator/read-kernel-state restarted)))
          (coordinator/submit-command!
           restarted {:command/type :generation/release-resolve
                      :generation/id :retry-gate-generation
                      :action :abandon :operator/id :test/operator
                      :reason :retain-authority
                      :evidence {:ticket :retry/abandon}}
           "retry-gate-abandon")
          (let [observation
                (canonical/with-content-id
                 :external-observation :observation/id
                 {:lease/id :retry-gate-lease :status :absent
                  :evidence {:ticket :retry/confirm}})]
            (coordinator/submit-command!
             restarted {:command/type :generation/release-resolve
                        :generation/id :retry-gate-generation
                        :action :confirm-external-state
                        :operator/id :test/operator
                        :evidence {:ticket :retry/confirm}
                        :observations {:retry-gate-lease observation}}
             "retry-gate-confirm")
            (let [final-state (coordinator/read-kernel-state restarted)
                  events (vec (mapcat :events
                                      (journal/read-batches log 0 nil)))]
              (is (= :released
                     (get-in final-state
                             [:generations :retry-gate-generation
                              :generation/status])))
              (is (= (equivalence/kernel-effect-observable final-state)
                     (equivalence/journal-effect-observable events))))))))))

(deftest missing-adapter-converges-to-durable-manual
  (let [{:keys [runtime journal build]} (fixture-runtime)
        _ (acquire-physical-lease!
           runtime build {:lease/id :missing-adapter-lease
                          :external-ref "mock:missing-adapter"})
        dispatch (trusted-dispatcher runtime {} {})]
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :missing-adapter-generation
                           :build/id (:build/id build)
                           :activation-ids #{:missing-adapter-activation}
                           :lease-ids #{:missing-adapter-lease}}
              :activations [{:activation/id :missing-adapter-activation
                             :generation/id :missing-adapter-generation}]}
     "missing-adapter-stage")
    (coordinator/submit-command! runtime {:command/type :generation/fail
                                          :generation/id
                                          :missing-adapter-generation}
                                 "missing-adapter-fail")
    (is (= :manual-reconciliation
           (:status (lifecycle/release-generation!
                     runtime dispatch :missing-adapter-generation {}
                     "missing-adapter-release"))))
    (let [state (coordinator/read-kernel-state runtime)
          offset (journal/last-offset journal)
          _ (coordinator/close-coordinator! runtime)
          restarted (coordinator/trusted-coordinator
                     journal [catalog] bootstrap-secret)
          restarted-dispatch (trusted-dispatcher restarted {} {})]
      (is (= :manual-reconciliation
             (get-in state [:generation-releases
                            :missing-adapter-generation :status])))
      (is (= :release-failed
             (get-in state [:leases :missing-adapter-lease :state])))
      (is (contains? (get-in state [:leases :missing-adapter-lease
                                    :owner-generations])
                     :missing-adapter-generation))
      (is (empty? (progress/progress-errors state)))
      (is (= :manual-reconciliation
             (:status (lifecycle/resume-generation-release!
                       restarted restarted-dispatch
                       :missing-adapter-generation
                       "missing-adapter-resume"))))
      (is (= offset (journal/last-offset journal)))
      (is (kernel/valid-state? (coordinator/read-kernel-state restarted))))))

(deftest generation-release-rejects-a-caller-token-substitution-before-append
  (let [{:keys [runtime journal build]} (fixture-runtime)
        lease (acquire-physical-lease!
               runtime build {:lease/id :token-lease
                              :external-ref "mock:pinned"})
        token (:recovery-token lease)
        forged (assoc-in token [:payload :idempotency-key] "other")]
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :token-g :build/id (:build/id build)
                           :activation-ids #{:token-a} :lease-ids #{:token-lease}}
              :activations [{:activation/id :token-a :generation/id :token-g}]}
     "token-stage")
    (coordinator/submit-command! runtime {:command/type :generation/fail
                                          :generation/id :token-g}
                                 "token-fail")
    (let [before (coordinator/read-kernel-state runtime)
          offset (journal/last-offset journal)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :generation/release
                             :generation/id :token-g
                             :release/provenance {:source :external
                                                  :admission/id
                                                  "token-release-forged"}
                             :release-tokens {:token-lease forged}
                             :release-intents
                             {:token-lease
                              (lifecycle/release-intent lease token 1)}}
                    "token-release-forged")))
      (is (= offset (journal/last-offset journal)))
      (is (= before (coordinator/read-kernel-state runtime))))))

(deftest dependent-leases-release-before-their-dependencies
  (let [{:keys [runtime build]} (fixture-runtime)]
    (doseq [lease [{:lease/id :base :lease/type :virtual :adapter :mock
                    :owner-generations #{} :fence 0}
                   {:lease/id :dependent :lease/type :virtual :adapter :mock
                    :depends-on #{:base} :owner-generations #{} :fence 0}]]
      (coordinator/submit-command! runtime {:command/type :lease/acquire :lease lease}
                                   (str "lease:" (:lease/id lease))))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :dependency-generation
                           :build/id (:build/id build)
                           :activation-ids #{:dependency-activation}
                           :lease-ids #{:base :dependent}}
              :activations [{:activation/id :dependency-activation
                             :generation/id :dependency-generation
                             :kind :entrypoint}]}
     "dependency-stage")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :dependency-generation}
                                 "dependency-ready")
    (coordinator/submit-command! runtime {:command/type :generation/activate
                                          :generation/id :dependency-generation}
                                 "dependency-active")
    (coordinator/submit-command! runtime {:command/type :generation/drain
                                          :generation/id :dependency-generation}
                                 "dependency-drain")
    (let [result (release-generation-continuation!
                  runtime nil :dependency-generation {} "dependency-release"
                  {:source :generation-drain
                   :generation/id :dependency-generation})]
      (is (= #{:base :dependent} (:released result)))
      (is (every? #(= :released (get-in (coordinator/read-kernel-state runtime)
                                        [:leases % :state]))
                  [:base :dependent]))))
  (is (= :wait (:action (lifecycle/release-retry-decision
                         {:release/attempt 2 :release/attempted-at 10} 12
                         {:base-delay 2 :max-delay 30 :max-attempts 4}))))
  (is (= :manual-reconciliation
         (:action (lifecycle/release-retry-decision
                   {:release/attempt 4 :release/attempted-at 10} 100
                   {:base-delay 2 :max-delay 30 :max-attempts 4})))))

(deftest failed-generation-release-dag-converges-to-durable-manual-and-retries
  (let [{:keys [runtime build]} (fixture-runtime)
        fail-dependent? (atom true)
        calls (atom [])
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ _] (throw (UnsupportedOperationException.)))
          (reconcile! [_ _] nil)
          (recover! [_ token]
            (swap! calls conj (get-in token [:payload :idempotency-key]))
            (if (and @fail-dependent?
                     (= "dependent" (get-in token [:payload :idempotency-key])))
              (adapter/recovery-outcome token :failed {:reason :forced})
              (adapter/recovery-outcome token :recovered)))
          (inspect! [_ _] nil))
        dispatch (trusted-dispatcher runtime {:mock boundary} {})]
    (acquire-physical-lease!
     runtime build {:lease/id :manual-base :external-ref :manual-base
                    :recovery-key "base"})
    (acquire-physical-lease!
     runtime build {:lease/id :manual-dependent :external-ref :manual-dependent
                    :depends-on #{:manual-base} :recovery-key "dependent"})
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :manual-generation
                           :build/id (:build/id build)
                           :activation-ids #{:manual-activation}
                           :lease-ids #{:manual-base :manual-dependent}}
              :activations [{:activation/id :manual-activation
                             :generation/id :manual-generation}]}
     "manual-generation-stage")
    (coordinator/submit-command!
     runtime {:command/type :generation/ready :generation/id :manual-generation}
     "manual-generation-ready")
    (coordinator/submit-command!
     runtime {:command/type :generation/activate :generation/id :manual-generation}
     "manual-generation-active")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :manual-generation :fence])]
      (coordinator/submit-command!
       runtime {:command/type :grant/register
                :grant {:grant/id :manual-grant
                        :generation/id :manual-generation
                        :activation/id :manual-activation :domain :production
                        :operations #{:test/effect} :fence fence}}
       "manual-generation-grant"))
    (coordinator/submit-command!
     runtime {:command/type :generation/drain :generation/id :manual-generation}
     "manual-generation-drain")
    (let [result (release-generation-continuation!
                  runtime dispatch :manual-generation {}
                  "manual-generation-release"
                  {:source :generation-drain
                   :generation/id :manual-generation})
          state (assert-journal-effect-fold! runtime)]
      (is (= :manual-reconciliation (:status result)))
      (is (= ["dependent"] @calls))
      (is (= :manual-reconciliation
             (get-in state [:generations :manual-generation :generation/status])))
      (is (= :manual-reconciliation
             (get-in state [:generation-releases :manual-generation :status])))
      (is (= :release-failed (get-in state [:leases :manual-dependent :state])))
      (is (= :release-blocked (get-in state [:leases :manual-base :state])))
      (is (every? #(contains? (get-in state [:leases % :owner-generations])
                              :manual-generation)
                  [:manual-base :manual-dependent]))
      (is (= :live (get-in state
                           [:borrowers [:generation-release :manual-generation]
                            :status])))
      (is (= :revoked (get-in state [:grants :manual-grant :status])))
      (is (= :manual-reconciliation
             (:status (lifecycle/resume-generation-release!
                       runtime dispatch :manual-generation "manual-supervisor")))))
    (reset! fail-dependent? false)
    (coordinator/submit-command!
     runtime {:command/type :generation/release-resolve
              :generation/id :manual-generation :action :retry
              :operator/id :test/release-operator
              :evidence {:ticket :test/retry}
              :release-intents
              {:manual-dependent {:intent/id :retry-dependent}
               :manual-base {:intent/id :retry-base}}}
     "manual-release-retry")
    (is (= :released
           (:status (lifecycle/resume-generation-release!
                     runtime dispatch :manual-generation "manual-retry-resume"))))
    (let [state (assert-journal-effect-fold! runtime)]
      (is (= ["dependent" "dependent" "base"] @calls))
      (is (= :released
             (get-in state [:generations :manual-generation :generation/status])))
      (is (= :released (get-in state [:leases :manual-base :state])))
      (is (= :released (get-in state [:leases :manual-dependent :state])))
      (is (= :released (get-in state
                               [:borrowers
                                [:generation-release :manual-generation]
                                :status])))
      (is (kernel/valid-state? state)))))

(deftest retained-generation-reactivation-revokes-old-fence-grants
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :rollback-old :rollback-old-a)
    (let [old-fence (get-in (coordinator/read-kernel-state runtime)
                            [:generations :rollback-old :fence])]
      (coordinator/submit-command!
       runtime {:command/type :grant/register
                :grant {:grant/id :rollback-old-grant
                        :generation/id :rollback-old
                        :activation/id :rollback-old-a :domain :production
                        :operations #{:test/effect} :fence old-fence}}
       "rollback-old-grant"))
    (stage-and-activate! runtime build :rollback-new :rollback-new-a)
    (coordinator/submit-command!
     runtime {:command/type :generation/retain :generation/id :rollback-old}
     "rollback-old-retain")
    (coordinator/submit-command!
     runtime {:command/type :generation/activate :generation/id :rollback-old}
     "rollback-old-reactivate")
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :rollback-old (:active-generation state)))
      (is (= :revoked (get-in state [:grants :rollback-old-grant :status])))
      (is (> (get-in state [:generations :rollback-old :fence]) 1))
      (is (kernel/valid-state? state)))))

(deftest adapters-publish-observational-equivalence-contracts
  (let [boundary (adapter/mock-adapter)
        lease {:share-key :shared :spec-hash :spec :contract-hash :contract
               :state :ready}]
    (is (= :mock/logical-resource-v1
           (:contract/id (adapter/observation-contract boundary))))
    (is (adapter/equivalent? boundary lease lease
                             (adapter/observation-contract boundary)))
    (is (not (adapter/equivalent? boundary lease (assoc lease :share-key :other)
                                  (adapter/observation-contract boundary))))))

(deftest real-process-and-database-adapters-release-resources
  (let [process (process-adapter/process-adapter)
        process-intent {:intent/id :p-intent :operation/id :p-op
                        :operation :process/start :idempotency-key "p-op"
                        :payload {:command ["/bin/sh" "-c" "sleep 30"]}
                        :fence 1}
        receipt (adapter/execute! process process-intent)
        database (database-adapter/database-branch-adapter)
        db-intent {:intent/id :db-intent :operation/id :db-op
                   :operation :database/branch :idempotency-key "db-op"
                   :payload {:branch/id :candidate-db :base :production}
                   :fence 1}
        db-receipt (adapter/execute! database db-intent)]
    (try
      (is (true? (get-in (adapter/inspect! process (:external-ref receipt))
                         [:observation :value :alive?])))
      (is (= :candidate-db (:external-ref db-receipt)))
      (is (= :recovered
             (:recovery/status
              (adapter/recover! database (:recovery-token db-receipt)))))
      (finally
        (is (= :recovered
               (:recovery/status
                (adapter/recover! process (:recovery-token receipt)))))))))

(deftest managed-process-drain-and-fence
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :worker :generation/id :g1 :activation/id :a1
                        :process/type :worker :handoff-mode :exclusive-fenced
                        :lease-ids #{:lease/shared}}}
     "register-process")
    (doseq [[status key] [[:starting "starting"] [:running "running"]]]
      (coordinator/submit-command! runtime
                                   {:command/type :process/change-status
                                    :process/id :worker :status status}
                                   key))
    (coordinator/submit-command! runtime
                                 {:command/type :process/task-begin
                                  :process/id :worker :task/id :task}
                                 "task-begin")
    (coordinator/submit-command! runtime
                                 {:command/type :process/change-status
                                  :process/id :worker :status :draining}
                                 "drain-process")
    (is (thrown? clojure.lang.ExceptionInfo
                 (coordinator/submit-command! runtime
                                              {:command/type :process/change-status
                                               :process/id :worker :status :stopped}
                                              "stop-directly")))
    (coordinator/submit-command! runtime
                                 {:command/type :process/task-complete
                                  :process/id :worker :task/id :task :result :late}
                                 "task-complete")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/revoke
                                  :generation/id :g1 :reason :security}
                                 "revoke")
    (is (= :revoked (get-in (coordinator/read-kernel-state runtime)
                            [:processes :worker :status])))))

(deftest process-handoff-and-lease-supervision-enforce-lifecycle-order
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :old :generation/id :g1 :activation/id :a1
                        :process/type :worker :handoff-mode :exclusive-fenced
                        :lease-ids #{:lease/shared} :fence 1}}
     "old-process")
    (doseq [status [:starting :running]]
      (coordinator/submit-command! runtime {:command/type :process/change-status
                                            :process/id :old :status status}
                                   (str "old-" status)))
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1 :fence])
          grant {:grant/id :process-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:process/start} :fence fence}
          intent {:intent/id :new-process-intent :operation/id :new-process-op
                  :generation/id :g1 :activation/id :a1 :grant/id :process-grant
                  :domain :production :adapter :mock :operation :process/start
                  :idempotency-key "new-process" :payload {}
                  :recovery-policy :required :fence fence}
          dispatch (trusted-dispatcher runtime {:mock boundary}
                                                  {[:mock :process/start] :recoverable})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "process-grant")
      (is (= :draining
             (:old/status
              (lifecycle/execute-handoff!
               {:runtime runtime :intent-dispatcher dispatch :adapters {:mock boundary}
                :mode :exclusive-fenced :old-process-id :old
                :new-process {:process/id :new :generation/id :g1 :activation/id :a1
                              :process/type :worker :handoff-mode :exclusive-fenced
                              :lease-ids #{:lease/shared} :fence 2}
                :start-intent intent
                :old-recovery-token {:recovery/id :old-stop :adapter :mock
                                     :handler :mock/release
                                     :payload {:idempotency-key "old-process"}}
                :request-prefix "handoff"}))))
      (is (= :running (get-in (coordinator/read-kernel-state runtime)
                              [:processes :new :status])))
      (is (= :draining (get-in (coordinator/read-kernel-state runtime)
                               [:processes :old :status])))
      (lifecycle/stop-process! runtime dispatch :old
                               {:recovery/id :old-stop :adapter :mock
                                :handler :mock/release
                                :payload {:idempotency-key "old-process"}}
                               "stop-old")
      (is (= :stopped (get-in (coordinator/read-kernel-state runtime)
                              [:processes :old :status])))
      (is (= :paused (:action (lifecycle/supervise-lease-health!
                              runtime :lease/shared :degraded :health :pause
                              "lease-health"))))
      (let [offset (journal/last-offset (:journal runtime))]
        (is (thrown? clojure.lang.ExceptionInfo
                     (coordinator/submit-command! runtime
                                                  {:command/type :run/begin
                                                   :run/id :blocked-run}
                                                  "blocked-run")))
        (is (= offset (journal/last-offset (:journal runtime))))))))

(deftest provider-bindings-scopes-and-stable-broker
  (let [interface {:interface/id [:example :service] :interface/version 1
                   :schema-hash "schema"}
        definitions {:provider {:provides {:service interface}}
                     :consumer {:requires {:service interface}}}
        bindings (provider/compile-bindings definitions {:consumer/service :provider})
        r1 (provider/broker-root {:p1 {:endpoint :one :weight 1}})
        r2 (provider/update-broker r1 :add :p2 {:endpoint :two :weight 1})]
    (is (= :provider (get-in bindings [[:consumer :service] :provider])))
    (is (= :tenant-provider
           (provider/resolve-scope {[:global] :global-provider
                                    [:tenant "a"] :tenant-provider}
                                   [:tenant "a" :session "s"] :nearest)))
    (is (= #{"a"}
           (get-in (provider/tighten-policy
                    {:network {:domains #{"a" "b"}}}
                    {:network {:domains #{"a" "c"}}})
                   [:network :domains])))
    (is (= 2 (count (:root/content r2))))
    (is (some? (provider/select-route r2 :request-key)))
    (is (= :p1 (first (provider/select-route
                       (provider/broker-root {:p1 {:load 1} :p2 {:load 9}})
                       :request-key {:strategy :least-loaded}))))
    (is (= :p2 (first (provider/select-route r2 :request-key
                                             {:strategy :explicit :target :p2}))))
    (let [many-definitions
          {:p1 {:provides {:service interface}}
           :p2 {:provides {:service interface}}
           :fanout {:requires {:service (assoc interface :selection :many)}}}
          many (provider/compile-bindings many-definitions
                                          {:fanout/service #{:p1 :p2}})]
      (is (= #{:p1 :p2}
             (set (map :provider (get-in many [[:fanout :service] :providers]))))))))

(deftest lease-supervisor-switches-only-through-the-durable-broker
  (let [{:keys [runtime build journal]} (fixture-runtime)
        _ (doseq [lease-id [:lease/failed :lease/replacement]]
            (coordinator/submit-command!
             runtime {:command/type :lease/acquire
                      :lease {:lease/id lease-id :lease/type :mock :adapter :mock
                              :owner-generations #{} :fence 0}}
             (str "broker-lease:" lease-id)))
        _ (coordinator/submit-command!
           runtime {:command/type :generation/stage
                    :generation {:generation/id :broker-generation
                                 :build/id (:build/id build)
                                 :activation-ids #{:broker-activation}
                                 :lease-ids #{:lease/failed :lease/replacement}}
                    :activations [{:activation/id :broker-activation
                                   :generation/id :broker-generation}]}
           "broker-generation-stage")
        _ (coordinator/submit-command!
           runtime {:command/type :generation/ready
                    :generation/id :broker-generation}
           "broker-generation-ready")
        _ (coordinator/submit-command!
           runtime {:command/type :generation/activate
                    :generation/id :broker-generation}
           "broker-generation-active")
        initial (provider/broker-root
                 {:failed {:lease/id :lease/failed :endpoint :old}
                  :healthy {:lease/id :lease/replacement :endpoint :healthy}})
        _ (provider/publish-durable-route!
           runtime :health-broker :broker-generation :broker-activation initial
           #{:lease/failed :lease/replacement} "health-broker-initial")
        result (lifecycle/supervise-lease-health!
                runtime :lease/failed :failed :health-check
                {:action :broker-switch :broker/id :health-broker
                 :provider/id :failed
                 :replacement-provider/id :replacement
                 :replacement-route {:lease/id :lease/replacement :endpoint :new}}
                "switch-broker")
        restarted (coordinator/coordinator journal)
        durable-route (get-in (coordinator/read-kernel-state restarted)
                              [:broker-routes :health-broker])]
    (is (= :broker-switched (:action result)))
    (is (= #{:healthy :replacement}
           (set (keys (:routes durable-route)))))
    (is (nil? (get-in durable-route [:routes :failed])))
    (is (= :live (get-in (coordinator/read-kernel-state restarted)
                         [:borrowers [:broker-route :health-broker] :status])))))

(deftest concurrent-route-updates-recompute-after-conflict-without-lost-change
  (let [{:keys [runtime build]} (fixture-runtime)
        lease-ids #{:route/p1 :route/p2 :route/p3}]
    (doseq [lease-id lease-ids]
      (coordinator/submit-command!
       runtime {:command/type :lease/acquire
                :lease {:lease/id lease-id :lease/type :mock :adapter :mock
                        :owner-generations #{} :fence 0}}
       (str "route-acquire:" lease-id)))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :route-generation
                           :build/id (:build/id build)
                           :activation-ids #{:route-activation}
                           :lease-ids lease-ids}
              :activations [{:activation/id :route-activation
                             :generation/id :route-generation}]}
     "route-generation-stage")
    (doseq [[command-type key]
            [[:generation/ready "route-generation-ready"]
             [:generation/activate "route-generation-active"]]]
      (coordinator/submit-command!
       runtime {:command/type command-type :generation/id :route-generation} key))
    (provider/publish-durable-route!
     runtime :concurrent-route :route-generation :route-activation
     (provider/broker-root {:p1 {:lease/id :route/p1}})
     #{:route/p1} "concurrent-route-initial")
    (let [original provider/publish-durable-route!
          first-attempts (atom 0)
          both-ready (promise)
          release (promise)]
      (with-redefs [provider/publish-durable-route!
                    (fn [& args]
                      (let [attempt (swap! first-attempts inc)]
                        (when (<= attempt 2)
                          (when (= attempt 2) (deliver both-ready true))
                          @release)
                        (apply original args)))]
        (let [add-p2 (future
                       (provider/apply-durable-route-operation!
                        runtime :concurrent-route
                        {:operation :add :provider/id :p2
                         :route {:lease/id :route/p2}}
                        {} "concurrent-add-p2"))
              add-p3 (future
                       (provider/apply-durable-route-operation!
                        runtime :concurrent-route
                        {:operation :add :provider/id :p3
                         :route {:lease/id :route/p3}}
                        {} "concurrent-add-p3"))]
          (is (true? (deref both-ready 5000 false)))
          (deliver release true)
          @add-p2
          @add-p3)))
    (is (= #{:p1 :p2 :p3}
           (set (keys (get-in (coordinator/read-kernel-state runtime)
                              [:broker-routes :concurrent-route :routes])))))
    (is (= 3 (count (get-in (coordinator/read-kernel-state runtime)
                            [:broker-routes :concurrent-route :lease-ids]))))))

(deftest reducer-state-migration-and-fencing
  (let [initial (root/make-root :application-state :state/v1 {:count 0})
        step (fn [state coeffects event]
               {:state (update state :count + (:amount event) (:bonus coeffects))
                :facts [] :commands [] :outbox []})
        result (reducer/reduce-event initial step {:bonus 1} {:amount 2})
        plan {:state/domain :session :mode :migrate :schema :state/v2
              :read-compat #{:state/v1} :write-compat #{:state/v2}
              :migration :state/v1-to-v2
              :rollback-policy :read-newer :fencing :required}
        migrated (reducer/migrate-root (:next-root result)
                                       #(assoc % :version 2) plan)]
    (is (= 3 (get-in result [:next-root :root/content :count])))
    (is (= :state/v2 (:root/schema migrated)))
    (is (= {:count 0} (:root/content initial)))
    (is (reducer/write-allowed? plan :state/v2 8 8))
    (is (not (reducer/write-allowed? plan :state/v2 7 8)))
    (let [runtime (reducer/reducer-runtime (root/memory-root-store)
                                           (reducer/application-log))
          step (fn [state _ _] {:state state :facts [] :commands [] :outbox []})
          old-plan {:state/domain :session :mode :versioned :schema :state/v1
                    :read-compat #{:state/v1} :write-compat #{:state/v1}
                    :migration nil :rollback-policy :select-root
                    :fencing :required}]
      (reducer/register-domain! runtime :session step plan migrated 8)
      (is (= :selected-historical-root
             (:action (reducer/apply-rollback! runtime :session initial old-plan))))
      (is (= (:root/id initial) (:root/id (reducer/domain-root runtime :session)))))))

(deftest persistent-reducer-runtime-recovers-and-linearizes-writers
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-reducer" (make-array FileAttribute 0)))
        log-path (str directory "/application.log")
        store (root/file-root-store (str directory "/roots"))
        log (reducer/file-application-log log-path)
        runtime (reducer/reducer-runtime store log)
        initial (root/make-root :application-state :counter/v1 {:count 0})
        step (fn [state _ event]
               {:state (update state :count + (:amount event))
                :facts [] :commands [] :outbox []})
        plan {:state/domain :counter :mode :versioned :schema :counter/v1
              :read-compat #{:counter/v1} :write-compat #{:counter/v1}
              :migration nil
              :rollback-policy :select-root :fencing :required}]
    (reducer/register-domain! runtime :counter step plan initial 1)
    (reducer/dispatch-event! runtime :counter {} {:amount 1} :counter/v1 1)
    (let [checkpoint (reducer/checkpoint-domain runtime :counter :cp :program 1)]
      (doseq [task (mapv (fn [_]
                           (future (reducer/dispatch-event!
                                    runtime :counter {} {:amount 1}
                                    :counter/v1 1)))
                         (range 100))]
        @task)
      (is (= 101 (get-in (reducer/domain-root runtime :counter)
                          [:root/content :count])))
      ;; A torn trailing frame is discarded; all durable inputs replay from cp.
      (spit log-path "torn-frame" :append true)
      (let [reopened-log (reducer/file-application-log log-path)
            restored (reducer/reducer-runtime store reopened-log)
            restored-root (reducer/restore-domain! restored :counter step plan
                                                   checkpoint 1)]
        (is (= 101 (get-in restored-root [:root/content :count])))
        (is (= (count (reducer/read-app-events log 0))
               (count (reducer/read-app-events reopened-log 0))))))
    (let [old-id (:root/id (reducer/domain-root runtime :counter))]
      (is (thrown? Exception
                   (reducer/commit-migration!
                    runtime :counter (fn [_] (throw (ex-info "bad migration" {})))
                    (assoc plan :schema :counter/v2
                           :read-compat #{:counter/v1}
                           :write-compat #{:counter/v2}))))
      (is (= old-id (:root/id (reducer/domain-root runtime :counter)))))))

(deftest reducer-commands-flow-through-durable-intents
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        store (root/memory-root-store)
        app-runtime (reducer/reducer-runtime store (reducer/application-log))]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime {:command/type :run/begin :run/id :app-run}
                                 "app-run")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1 :fence])
          grant {:grant/id :app-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:mock/read} :fence fence}
          intent {:intent/id :app-intent :operation/id :app-operation
                  :generation/id :g1 :activation/id :a1 :grant/id :app-grant
                  :domain :production :adapter :mock :operation :mock/read
                  :idempotency-key "app-read" :payload {:value 7}
                  :recovery-policy :retain :fence fence}
          command {:command/id :app-command :command/type :mock/read
                   :lease-ids #{:lease/shared} :intent intent}
          step (fn [state _ event]
                 {:state (update state :events (fnil conj []) (:event/type event))
                  :facts [] :commands (if (= :request (:event/type event))
                                        [(:command event)] [])
                  :outbox []})
          plan {:state/domain :app :mode :versioned :schema :app/v1
                :read-compat #{:app/v1} :write-compat #{:app/v1}
                :migration nil
                :rollback-policy :select-root :fencing :required}
          dispatch (trusted-dispatcher runtime {:mock boundary}
                                                  {[:mock :mock/read] :recoverable})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "app-grant")
      (reducer/register-domain! app-runtime :app step plan
                                (root/make-root :application-state :app/v1 {}) fence)
      (let [result (application/execute-reducer-output!
                    runtime app-runtime dispatch :app :app-run {}
                    {:event/type :request :command command}
                    :app/v1 fence "app-step")]
        (is (= :completed (get-in (coordinator/read-kernel-state runtime)
                                  [:commands :app-command :status])))
        (is (= 7 (get-in result [:command-results 0 :receipt :result :value])))
        (let [after-first (:root/id (reducer/domain-root app-runtime :app))]
          (application/execute-reducer-output!
           runtime app-runtime dispatch :app :app-run {}
           {:event/type :request :command command} :app/v1 fence "app-step")
          (is (= after-first (:root/id (reducer/domain-root app-runtime :app)))))
        ;; Re-entering the same workflow is idempotent at every kernel request key.
        (is (= :app-command
               (get-in (application/execute-command!
                        runtime dispatch :app-run command "app-step")
                       [:command/id])))
        (coordinator/submit-command! runtime {:command/type :run/complete
                                              :run/id :app-run}
                                     "complete-app-run")
        (let [before (:root/id (reducer/domain-root app-runtime :app))]
          (is (= :isolated
                 (:status (application/deliver-command-result!
                           runtime app-runtime :app :app-run
                           (first (:command-results result)) {}
                           :app/v1 fence))))
          (is (= before (:root/id (reducer/domain-root app-runtime :app))))
          (is (some #(= :command/late-result (:audit/type %))
                    (:audit (coordinator/read-kernel-state runtime)))))))))

(deftest multiversion-dual-write-shares-watermark-and-publishes-all-or-none
  (let [runtime (reducer/reducer-runtime (root/memory-root-store)
                                         (reducer/application-log))
        step (fn [state _ event]
               {:state (update state :count + (:amount event))
                :facts [] :commands [] :outbox []})
        failing-step (fn [_ _ _] (throw (ex-info "version failed" {})))
        plan (fn [domain schema]
               {:state/domain domain :mode :shared-compatible :schema schema
                :read-compat #{schema} :write-compat #{schema} :migration nil
                :rollback-policy :read-newer :fencing :required})]
    (reducer/register-domain! runtime :v1 step (plan :v1 :schema/v1)
                              (root/make-root :application-state :schema/v1 {:count 0}) 3)
    (reducer/register-domain! runtime :v2 step (plan :v2 :schema/v2)
                              (root/make-root :application-state :schema/v2 {:count 0}) 3)
    (let [result (reducer/dispatch-multiversion!
                  runtime [{:domain :v1 :coeffects {} :event {:amount 2}
                            :writer-schema :schema/v1 :writer-fence 3}
                           {:domain :v2 :coeffects {} :event {:amount 2}
                            :writer-schema :schema/v2 :writer-fence 3}])]
      (is (integer? (:event/watermark result)))
      (is (= 2 (get-in (reducer/domain-root runtime :v1) [:root/content :count])))
      (is (= 2 (get-in (reducer/domain-root runtime :v2) [:root/content :count]))))
    (reducer/register-domain! runtime :broken failing-step (plan :broken :schema/bad)
                              (root/make-root :application-state :schema/bad {:count 0}) 3)
    (let [v1-before (:root/id (reducer/domain-root runtime :v1))
          broken-before (:root/id (reducer/domain-root runtime :broken))]
      (is (thrown? Exception
                   (reducer/dispatch-multiversion!
                    runtime [{:domain :v1 :coeffects {} :event {:amount 1}
                              :writer-schema :schema/v1 :writer-fence 3}
                             {:domain :broken :coeffects {} :event {:amount 1}
                              :writer-schema :schema/bad :writer-fence 3}])))
      (is (= v1-before (:root/id (reducer/domain-root runtime :v1))))
      (is (= broken-before (:root/id (reducer/domain-root runtime :broken)))))))

(deftest state-mode-retirement-and-derived-rebuild-have-explicit-semantics
  (let [runtime (reducer/reducer-runtime (root/memory-root-store)
                                         (reducer/application-log))
        step (fn [state _ _] {:state state :facts [] :commands [] :outbox []})
        plan (fn [domain mode]
               {:state/domain domain :mode mode :schema :state/v1
                :read-compat #{:state/v1} :write-compat #{:state/v1}
                :migration nil :rollback-policy :select-root :fencing :none})]
    (doseq [[domain mode] [[:local :activation-local]
                           [:derived :derived]
                           [:retained :retain]]]
      (reducer/register-domain!
       runtime domain step (plan domain mode)
       (root/make-root :application-state :state/v1 {:domain domain}) 0
       {:generation/id :g1 :activation/id :a1}))
    (let [retired (reducer/retire-generation-state! runtime :g1 :generation-release)]
      (is (= :discarded (get-in retired [:local :action])))
      (is (nil? (reducer/domain-root runtime :local)))
      (is (= :invalidated (get-in @(:domains runtime) [:derived :status])))
      (is (= :ready (get-in @(:domains runtime) [:retained :status])))
      (is (nil? (get-in @(:domains runtime) [:retained :generation/id]))))
    (let [next-root (reducer/rederive-domain! runtime :derived
                                              (fn [input] {:derived input}) 42)]
      (is (= {:derived 42} (:root/content next-root)))
      (is (= :ready (get-in @(:domains runtime) [:derived :status]))))))

(deftest outbox-candidate-sink-production-commit-and-compensation
  (let [{:keys [runtime build]} (fixture-runtime)
        email (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime {:command/type :run/begin :run/id :mail-run}
                                 "mail-run")
    (let [fence (get-in (coordinator/read-kernel-state runtime) [:generations :g1 :fence])
          grant {:grant/id :mail-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:email/send} :fence fence}
          item {:outbox/id :mail :run/id :mail-run :generation/id :g1
                :activation/id :a1 :domain :production :type :email/send
                :payload {:to "user@example.test"} :idempotency-key "mail"}
          intent {:intent/id :mail-intent :operation/id :mail-operation
                  :generation/id :g1 :activation/id :a1 :grant/id :mail-grant
                  :domain :production :adapter :email :operation :email/send
                  :idempotency-key "mail" :payload (:payload item)
                  :recovery-policy :retain :fence fence}
          dispatch (trusted-dispatcher runtime {:email email}
                                                  {[:email :email/send] :recoverable})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "mail-grant")
      (outbox/stage! runtime item "stage-mail")
      (outbox/commit! runtime dispatch :mail intent)
      (is (= :committed (get-in (coordinator/read-kernel-state runtime)
                                [:outbox :mail :status])))
      (outbox/compensate! runtime :mail {:type :email/correction} :wrong-address)
      (is (= :compensating (get-in (coordinator/read-kernel-state runtime)
                                   [:outbox :mail :status])))
      (coordinator/submit-command! runtime
                                   {:command/type :outbox/compensation-result
                                    :outbox/id :mail :status :compensation-failed
                                    :error {:reason :temporary}}
                                   "mail-compensation-failed")
      (outbox/compensate! runtime :mail nil :retry)
      (is (= :compensating (get-in (coordinator/read-kernel-state runtime)
                                   [:outbox :mail :status])))
      (is (= 2 (get-in (coordinator/read-kernel-state runtime)
                       [:outbox :mail :compensation-attempt]))))))

(deftest outbox-policy-crash-reconciliation-and-executable-compensation
  (let [{:keys [runtime journal build]} (fixture-runtime)
        email (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime {:command/type :run/begin :run/id :out-run}
                                 "out-run")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1 :fence])
          grant {:grant/id :out-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:email/send :email/correct}
                 :fence fence}
          item (fn [id key]
                 {:outbox/id id :run/id :out-run :generation/id :g1
                  :activation/id :a1 :domain :production :type :email/send
                  :payload {:to "user@example.test"} :idempotency-key key
                  :commit-policy :after-run-complete})
          intent (fn [id operation-id operation key]
                   {:intent/id id :operation/id operation-id
                    :generation/id :g1 :activation/id :a1 :grant/id :out-grant
                    :domain :production :adapter :email :operation operation
                    :idempotency-key key :payload {:to "user@example.test"}
                    :recovery-policy :retain :fence fence})
          dispatch (trusted-dispatcher
                    runtime {:email email}
                    {[:email :email/send] :recoverable
                     [:email :email/correct] :recoverable})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "out-grant")
      (doseq [[id key] [[:policy "policy"] [:receipt-crash "receipt-crash"]
                        [:manual "manual"]]]
        (outbox/stage! runtime (item id key) (str "stage-" id)))
      (is (thrown? clojure.lang.ExceptionInfo
                   (outbox/commit! runtime dispatch :policy
                                   (intent :policy-intent :policy-op :email/send
                                           "policy")
                                   {:run-completed? false})))
      (coordinator/submit-command! runtime {:command/type :run/complete
                                            :run/id :out-run}
                                   "complete-out-run")
      (outbox/commit! runtime dispatch :policy
                      (intent :policy-intent :policy-op :email/send "policy")
                      {:run-completed? true})
      ;; Receipt is durable, but the Outbox result event is lost at the crash.
      (coordinator/submit-command! runtime {:command/type :outbox/begin-commit
                                            :outbox/id :receipt-crash
                                            :intent (intent :receipt-crash-intent
                                                            :receipt-crash-op
                                                            :email/send
                                                            "receipt-crash")}
                                   "begin-receipt-crash")
      (dispatcher/dispatch-intent! dispatch :receipt-crash-intent)
      (coordinator/close-coordinator! runtime)
      (let [restarted (coordinator/trusted-coordinator
                       journal [catalog] bootstrap-secret)
            restarted-dispatch (trusted-dispatcher
                                restarted {:email email}
                                {[:email :email/send] :recoverable
                                 [:email :email/correct] :recoverable})]
        (outbox/reconcile! restarted restarted-dispatch :receipt-crash
                           :receipt-crash-intent)
        (is (= :committed (get-in (coordinator/read-kernel-state restarted)
                                  [:outbox :receipt-crash :status])))
        ;; External success without a Receipt enters Manual, then a query confirms it.
        (coordinator/submit-command! restarted
                                     {:command/type :outbox/begin-commit
                                      :outbox/id :manual
                                      :intent (intent :manual-intent :manual-op
                                                      :email/send "manual")}
                                     "begin-manual")
        (let [manual-intent (intent :manual-intent :manual-op :email/send "manual")]
          (coordinator/submit-command! restarted {:command/type :intent/dispatch
                                                  :intent/id :manual-intent}
                                       "manual-dispatch")
          (adapter/execute!
           email (get-in (coordinator/read-kernel-state restarted)
                         [:intents (:intent/id manual-intent)]))
          (coordinator/submit-command! restarted
                                       {:command/type :outbox/record-result
                                        :outbox/id :manual
                                        :status :manual-reconciliation
                                        :error {:reason :receipt-lost}}
                                       "manual-state")
          (outbox/reconcile! restarted restarted-dispatch :manual :manual-intent)
          (is (= :committed (get-in (coordinator/read-kernel-state restarted)
                                    [:outbox :manual :status]))))
        (outbox/compensate! restarted :policy {:type :email/correct} :correction)
        (outbox/execute-compensation!
         restarted restarted-dispatch :policy
         (intent :compensation-intent :compensation-op :email/correct "correction"))
        (is (= :compensated (get-in (coordinator/read-kernel-state restarted)
                                    [:outbox :policy :status]))))
      (is (= 4 (count @(:operations email)))))))

(deftest kernel-outbox-namespace-aggregates-invariants-and-authority
  (let [id :detached-outbox
        state (-> (kernel/initial-state)
                  (assoc-in [:outbox id]
                            {:outbox/id id :status :committed})
                  (assoc-in [:borrowers [:outbox-commit id]]
                            {:status :live}))
        domain-errors (kernel-outbox/invariant-errors state)]
    (is (= [{:invariant :outbox/commit-borrower :outbox/id id}]
           domain-errors))
    (is (every? (set (kernel/invariant-errors state)) domain-errors)))
  (let [intent {:intent/id :detached-intent
                :intent/kind :outbox/commit
                :outbox/id :detached-outbox
                :status :pending}]
    (is (= (kernel/special-intent-authority-errors
            (kernel/initial-state) intent)
           (kernel-outbox/intent-authority-errors
            (kernel/initial-state) intent kernel/intent-authority-errors)))))

(deftest kernel-recovery-namespace-aggregates-invariants
  (let [id :detached-recovery
        state (assoc-in (kernel/initial-state) [:recoveries id]
                        {:recovery/id id
                         :generation/id :missing-generation
                         :activation/id :missing-activation
                         :recovery/graph {:token-a #{}}
                         :recovery/tokens {}})
        domain-errors (kernel-recovery/invariant-errors state)]
    (is (some #(= :recovery/token-closure (:invariant %)) domain-errors))
    (is (some #(= :recovery/generation-manifest-closure (:invariant %))
              domain-errors))
    (is (every? (set (kernel/invariant-errors state)) domain-errors))))

(deftest sci-sandbox-and-agent-proposals
  (is (= 6 (sandbox/invoke-pure '(fn [x] (* x 2)) [3] 1000)))
  (is (thrown? clojure.lang.ExceptionInfo
               (sandbox/eval-form '(java.lang.System/exit 0) {})))
  (let [base (program/normalize-program catalog program-form)
        old-kind (get-in base [:definitions :consumer :kind])
        p {:proposal/id :proposal :base-program (:program/id base)
           :patch [{:op :replace :path [:definitions :consumer :kind]
                    :expected-hash (canonical/sha256 old-kind) :value :value}]}
        {:keys [candidate]} (proposal/apply-proposal catalog base p)]
    (is (not= (:program/id base) (:program/id candidate)))
    (is (= :evaluation/legacy-evaluator-disabled
           (:error/type
            (ex-data
             (try
               (proposal/sealed-evaluate
                candidate [{:id :math :form '(fn [x] (+ x 1))
                            :args [1] :expected 2}])
               (catch clojure.lang.ExceptionInfo e e))))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (proposal/validate-patch!
                  {:op :replace :path [:journal] :value {}})))))

(deftest blob-revision-repository-and-case-studies
  (let [blobs (root/memory-blob-store)
        blob-id (root/put-blob! blobs "hello")
        repo (repository/repository)
        base (program/normalize-program catalog program-form)
        revision (program/make-revision {:parents [] :patch [] :author {:type :human}
                                         :created-at 0 :program/id (:program/id base)})]
    (is (= "hello" (String. ^bytes (root/get-blob blobs blob-id) "UTF-8")))
    (repository/store-program! repo base)
    (repository/store-revision! repo revision)
    (let [{:keys [program revision]}
          (repository/apply-revision-patch
           repo catalog (:revision/id revision)
           [{:op :replace :path [:definitions :consumer :kind]
             :expected-hash (canonical/sha256 :process) :value :value}]
           {:author {:type :agent} :created-at 1})]
      (is (= :value (get-in program [:definitions :consumer :kind])))
      (is (= #{(:revision/id revision)}
             (repository/list-descendants repo (:revision/id (repository/read-revision
                                                               repo (first (:parents revision))))))))
    (let [cordis (examples/cordis-like-service-graph)
          koishi (examples/koishi-like-plugin-system)
          harness-form {:definitions {:planner {:kind :value :handler '(fn [x] x)}}
                        :wiring {} :resources {} :policies {}}
          harness (examples/agent-harness-evolution catalog harness-form)]
      (is (= :model-b (first (:selected cordis))))
      (is (nil? (get-in koishi [:disabled :target-roots :commands
                                :root/content :search])))
      (is (= "hello" (get-in harness [:run :next-root :root/content
                                      :last :message]))))
    (let [cordis-live (examples/cordis-like-live-upgrade catalog program-form)
          koishi-live (examples/koishi-like-live-upgrade catalog program-form)
          harness-form {:definitions {:planner {:kind :value
                                                :handler '(fn [x] x)}}
                        :wiring {} :resources {} :policies {}}
          harness-live (examples/agent-harness-live-upgrade catalog harness-form)]
      (is (= :cordis-g1 (get-in cordis-live [:state :runs :cordis-old
                                             :generation/id])))
      (is (= :cordis-g2 (get-in cordis-live [:state :runs :cordis-new
                                             :generation/id])))
      (is (= :model-b (first (:new-route cordis-live))))
      (is (= :koishi-g2 (get-in koishi-live [:state :active-generation])))
      (is (= :agent-g2 (get-in harness-live [:state :active-generation])))
      (is (= {:selected :agent-g1 :final :agent-g2}
             (:rollback harness-live)))
      (is (= :retained
             (get-in harness-live [:state :generations :agent-g1
                                   :generation/status])))
      (is (= :agent-g1
             (get-in harness-live [:state :runs :agent-old-run
                                   :generation/id])))
      (is (= :agent-g2
             (get-in harness-live [:state :runs :agent-new-run
                                   :generation/id])))
      (is (= :validated (get-in harness-live [:proposal :proposal :decision]))))))

(deftest external-success-before-receipt-is-reconciled-after-restart
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (let [fence (get-in (coordinator/read-kernel-state runtime) [:generations :g1 :fence])
          grant {:grant/id :crash-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:mock/write} :fence fence}
          intent {:intent/id :crash-intent :operation/id :crash-operation
                  :generation/id :g1 :activation/id :a1 :grant/id :crash-grant
                  :domain :production :adapter :mock :operation :mock/write
                  :idempotency-key "crash-window" :payload {:value 1}
                  :recovery-policy :required :fence fence}]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "crash-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create :intent intent}
                                   "crash-intent")
      ;; External effect happens, then the coordinator crashes before recording Receipt.
      (adapter/execute! boundary
                        (get-in (coordinator/read-kernel-state runtime)
                                [:intents :crash-intent]))
      (coordinator/close-coordinator! runtime)
      (let [restarted (coordinator/trusted-coordinator
                       journal [catalog] bootstrap-secret)
            dispatch (trusted-dispatcher restarted {:mock boundary}
                                                      {[:mock :mock/write] :recoverable})
            receipt (dispatcher/reconcile-intent! dispatch :crash-intent)]
        (is (= :succeeded (:status receipt)))
        (is (= :succeeded (get-in (coordinator/read-kernel-state restarted)
                                  [:intents :crash-intent :status])))
        (is (= 1 (count @(:operations boundary))))))))

(deftest recovery-execution-is-journaled-and-releases-its-borrower
  (let [{:keys [runtime build]} (fixture-runtime)
        mock (adapter/mock-adapter)
        dispatch (trusted-dispatcher runtime {:mock mock} {})]
    (stage-and-activate! runtime build :g1 :a1)
    (let [tokens {:callback (record-recovery-source!
                             runtime :g1 :a1 :mock :callback
                             {:idempotency-key "callback"})}
          recovery (attach-test-process-parent!
                    runtime
                    {:recovery/id :cleanup :generation/id :g1 :activation/id :a1
                     :lease-ids #{:lease/shared}
                     :recovery/graph {:callback #{}}}
                    (:callback tokens))]
      (is (= [:callback]
             (mapv first (recovery/execute-recovery! runtime dispatch
                                                             recovery tokens))))
      (is (= :completed (get-in (coordinator/read-kernel-state runtime)
                                [:recoveries :cleanup :status])))
      (is (= :released (get-in (coordinator/read-kernel-state runtime)
                               [:borrowers [:recovery :cleanup] :status])))
      (finish-test-process-parent! runtime recovery))))

(deftest recovery-graph-resumes-after-a-partial-failure
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom [])
        fail-once? (atom true)
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ _] nil)
          (reconcile! [_ _] nil)
          (recover! [_ token]
            (swap! calls conj (:recovery/id token))
            (when (compare-and-set! fail-once? true false)
              (throw (ex-info "transient recovery failure" {})))
            (adapter/recovery-outcome token :recovered))
          (inspect! [_ _] nil))
        dispatch (trusted-dispatcher runtime {:test boundary} {})]
    (stage-and-activate! runtime build :g1 :a1)
    (let [plan {:recovery/id :resumable :generation/id :g1 :activation/id :a1
                :lease-ids #{:lease/shared} :recovery/graph {:step #{}}}
          tokens {:step (record-recovery-source!
                         runtime :g1 :a1 :test :step {})}
          plan (attach-test-process-parent! runtime plan (:step tokens))]
      (is (thrown? Exception
                   (recovery/execute-recovery! runtime dispatch plan tokens)))
      (is (= :failed (get-in (coordinator/read-kernel-state runtime)
                             [:recoveries :resumable :status])))
      (is (= :recovered
             (get-in (recovery/execute-recovery! runtime dispatch plan tokens)
                     [0 1 :recovery/status])))
      (is (= [:step :step] @calls))
      (is (= :completed (get-in (coordinator/read-kernel-state runtime)
                                [:recoveries :resumable :status])))
      (is (= :released (get-in (coordinator/read-kernel-state runtime)
                               [:borrowers [:recovery :resumable] :status])))
      (finish-test-process-parent! runtime plan))))

(deftest failed-candidate-discards-output-recovers-and-releases-resources
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (process-adapter/process-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :candidate-lease :lease/type :mock
                      :adapter :mock :owner-generations #{}}}
     "candidate-lease")
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :candidate-transition}}
     "candidate-transition")
    (coordinator/submit-command!
     runtime {:command/type :transition/change-status
              :transition/id :candidate-transition :status :applying}
     "candidate-applying")
    (lifecycle/stage-generation!
     runtime {:generation/id :candidate :build/id (:build/id build)
              :activation-ids #{:candidate-activation}
              :lease-ids #{:candidate-lease}}
     [{:activation/id :candidate-activation :generation/id :candidate
       :kind :entrypoint}]
     "candidate")
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :candidate-validation
              :generation/id :candidate :domain :candidate}
     "candidate-validation")
    (outbox/stage!
     runtime {:outbox/id :candidate-output :run/id :candidate-validation
              :generation/id :candidate :activation/id :candidate-activation
              :domain :candidate :type :email/send :payload {}}
     "candidate-output")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :candidate :fence])
          grant {:grant/id :candidate-process-grant :generation/id :candidate
                 :activation/id :candidate-activation :domain :candidate
                 :operations #{:process/start} :fence fence}
          intent {:intent/id :candidate-process-intent
                  :operation/id :candidate-process-operation
                  :generation/id :candidate :activation/id :candidate-activation
                  :grant/id :candidate-process-grant :domain :candidate
                  :adapter :process :operation :process/start
                  :idempotency-key "candidate-process"
                  :payload {:command ["/bin/sh" "-c" "sleep 30"]}
                  :recovery-policy :required :fence fence}
          dispatch (trusted-dispatcher runtime {:process boundary}
                                                  {[:process :process/start] :ephemeral})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "candidate-process-grant")
      (let [receipt (lifecycle/start-process!
                     runtime dispatch
                     {:process/id :candidate-process :generation/id :candidate
                      :activation/id :candidate-activation :process/type :worker
                      :handoff-mode :overlap-safe :lease-ids #{:candidate-lease}
                      :fence fence}
                     intent "candidate-process")
            token (:recovery-token receipt)]
        (try
          (is (= {:transition/id :candidate-transition :status :aborted}
                 (lifecycle/abort-candidate!
                  runtime dispatch :candidate-transition :candidate
                  {:recovery/id :candidate-cleanup :generation/id :candidate
                   :activation/id :candidate-activation
                   :lease-ids #{:candidate-lease}
                   :recovery/graph {(:recovery/id token) #{}}}
                  {(:recovery/id token) token}
                  :sealed-test-failed "abort-candidate")))
          (is (= :absent (:inspection/status
                          (adapter/inspect! boundary (:external-ref receipt)))))
          (finally
            (when (adapter/inspect! boundary (:external-ref receipt))
              (adapter/recover! boundary token))))))
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :g1 (:active-generation state)))
      (is (= :released (get-in state [:generations :candidate
                                      :generation/status])))
      (is (= :released (get-in state [:leases :candidate-lease :state])))
      (is (= :stopped (get-in state [:processes :candidate-process :status])))
      (is (= :discarded (get-in state [:outbox :candidate-output :status])))
      (is (empty? (kernel/borrowers-of state :candidate)))
      (is (kernel/valid-state? state)))))

(deftest abort-candidate-uses-trusted-dispatcher-for-physical-release
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        acquisition (adapter/execute!
                     boundary {:intent/id :abort-external-acquire
                               :operation/id :abort-external-operation
                               :idempotency-key "abort-physical"
                               :status :pending :adapter :mock
                               :catalog/id (:catalog/id catalog) :fence 0
                               :payload {} :recovery-policy :required})
        _ (acquire-physical-lease!
           runtime build {:lease/id :abort-physical-lease
                          :external-ref (:external-ref acquisition)
                          :recovery-key "abort-physical"})
        dispatch (trusted-dispatcher runtime {:mock boundary} {})]
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :abort-physical-transition}}
     "abort-physical-transition")
    (coordinator/submit-command!
     runtime {:command/type :transition/change-status
              :transition/id :abort-physical-transition :status :applying}
     "abort-physical-applying")
    (lifecycle/stage-generation!
     runtime {:generation/id :abort-physical-generation
              :build/id (:build/id build)
              :activation-ids #{:abort-physical-activation}
              :lease-ids #{:abort-physical-lease}}
     [{:activation/id :abort-physical-activation
       :generation/id :abort-physical-generation}]
     "abort-physical-stage")
    (is (some? (adapter/inspect! boundary (:external-ref acquisition))))
    (is (= {:transition/id :abort-physical-transition :status :aborted}
           (lifecycle/abort-candidate!
            runtime dispatch :abort-physical-transition
            :abort-physical-generation
            {:recovery/id :abort-physical-recovery
             :generation/id :abort-physical-generation
             :activation/id :abort-physical-activation
             :lease-ids #{:abort-physical-lease}
             :recovery/graph {}}
            {} :candidate-rejected "abort-physical")))
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :absent (:inspection/status
                      (adapter/inspect! boundary (:external-ref acquisition)))))
      (is (= :released
             (get-in state [:leases :abort-physical-lease :state])))
      (is (= :released
             (get-in state [:generations :abort-physical-generation
                            :generation/status])))
      (is (= :aborted
             (get-in state [:transitions :abort-physical-transition :status])))
      (is (kernel/valid-state? state)))))

(deftest abort-candidate-physical-release-resumes-after-replay
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        acquisition (adapter/execute!
                     boundary {:intent/id :abort-replay-acquire
                               :operation/id :abort-replay-operation
                               :idempotency-key "abort-replay-physical"
                               :status :pending :adapter :mock
                               :catalog/id (:catalog/id catalog) :fence 0
                               :payload {} :recovery-policy :required})
        _ (acquire-physical-lease!
           runtime build {:lease/id :abort-replay-lease
                          :external-ref (:external-ref acquisition)
                          :recovery-key "abort-replay-physical"})
        recovery-plan {:recovery/id :abort-replay-recovery
                       :generation/id :abort-replay-generation
                       :activation/id :abort-replay-activation
                       :lease-ids #{:abort-replay-lease}
                       :recovery/graph {}}
        dispatch (trusted-dispatcher runtime {:mock boundary} {})]
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :abort-replay-transition}}
     "abort-replay-transition")
    (coordinator/submit-command!
     runtime {:command/type :transition/change-status
              :transition/id :abort-replay-transition :status :applying}
     "abort-replay-applying")
    (lifecycle/stage-generation!
     runtime {:generation/id :abort-replay-generation
              :build/id (:build/id build)
              :activation-ids #{:abort-replay-activation}
              :lease-ids #{:abort-replay-lease}}
     [{:activation/id :abort-replay-activation
       :generation/id :abort-replay-generation}]
     "abort-replay-stage")
    (submit-recovery-admission!
     dispatch {:command/type :transition/change-status
               :transition/id :abort-replay-transition :status :aborting
              :candidate-generation :abort-replay-generation
              :recovery recovery-plan :failure :test}
     "abort-replay-aborting")
    (recovery/execute-recovery! runtime dispatch recovery-plan {})
    (coordinator/submit-command!
     runtime {:command/type :generation/fail
              :generation/id :abort-replay-generation :reason :test}
     "abort-replay-failed")
    (coordinator/close-coordinator! runtime)
    (let [restarted (coordinator/trusted-coordinator journal [catalog]
                                                     bootstrap-secret)
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:mock boundary} :policies {}
                   :bootstrap-secret bootstrap-secret})
          state (coordinator/read-kernel-state restarted)]
      (is (empty? (:errors report)))
      (is (empty? (:manual report)))
      (is (= :aborted
             (get-in state [:transitions :abort-replay-transition :status])))
      (is (= :released
             (get-in state [:generations :abort-replay-generation
                            :generation/status])))
      (is (= :released (get-in state [:leases :abort-replay-lease :state])))
      (is (= :absent (:inspection/status
                      (adapter/inspect! boundary (:external-ref acquisition)))))
      (is (kernel/valid-state? state)))))

(deftest repeated-cutover-drain-retain-and-replay-remain-valid
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g0 :a0)
    (doseq [n (range 1 51)]
      (let [previous (keyword (str "g" (dec n)))
            generation (keyword (str "g" n))
            activation (keyword (str "a" n))
            run-id (keyword (str "run" n))]
        (coordinator/submit-command! runtime
                                     {:command/type :run/begin :run/id run-id}
                                     (str "begin-long-" n))
        (stage-and-activate! runtime build generation activation)
        (coordinator/submit-command! runtime
                                     {:command/type :run/complete :run/id run-id}
                                     (str "complete-long-" n))
        (coordinator/submit-command! runtime
                                     {:command/type :generation/retain
                                      :generation/id previous}
                                     (str "retain-long-" n))
        (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))
    (let [replayed (coordinator/coordinator journal)]
      (is (= (:kernel/root (coordinator/read-kernel-state runtime))
             (:kernel/root (coordinator/read-kernel-state replayed))))
      (is (= :g50 (:active-generation (coordinator/read-kernel-state replayed)))))))

(deftest grant-fence-candidate-emission-and-event-schema-security
  (let [{:keys [runtime journal build]} (fixture-runtime)
        emission-adapter (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command!
     runtime
     {:command/type :generation/stage
      :generation {:generation/id :candidate-g2 :build/id (:build/id build)
                   :activation-ids #{:candidate-a2} :lease-ids #{:lease/shared}}
      :activations [{:activation/id :candidate-a2
                     :generation/id :candidate-g2 :kind :entrypoint}]}
     "stage-candidate-g2")
    (coordinator/submit-command! runtime {:command/type :run/begin
                                          :run/id :candidate-run
                                          :generation/id :candidate-g2
                                          :activation/id :candidate-a2
                                          :domain :candidate}
                                 "candidate-run")
    (let [fence (get-in (coordinator/read-kernel-state runtime) [:generations :g1 :fence])
          candidate {:outbox/id :candidate-mail :run/id :candidate-run
                     :generation/id :candidate-g2 :activation/id :candidate-a2
                     :domain :candidate
                     :type :email/send :payload {:to "nobody@example.test"}}
          fake-intent {:intent/id :fake :operation/id :fake-op :grant/id :missing
                       :generation/id :g1 :activation/id :a1 :domain :candidate
                       :adapter :email :operation :email/send :fence fence
                       :idempotency-key "fake" :payload {} :recovery-policy :retain}]
      (outbox/stage! runtime candidate "candidate-outbox")
      (is (= :simulated
             (:status (outbox/commit! runtime nil :candidate-mail nil))))
      (is (empty? @(:operations emission-adapter)))
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command! runtime
                                                {:command/type :intent/create
                                                 :intent fake-intent}
                                                "fake-intent")))
      (let [grant {:grant/id :old-grant :generation/id :g1 :activation/id :a1
                   :domain :production :operations #{:email/send} :fence fence}
            intent (assoc fake-intent :intent/id :old-intent :grant/id :old-grant
                          :operation/id :old-op :idempotency-key "old"
                          :domain :production)]
        (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                     "old-grant")
        (coordinator/submit-command! runtime {:command/type :intent/create :intent intent}
                                     "old-intent")
        (coordinator/submit-command! runtime {:command/type :generation/revoke
                                              :generation/id :g1 :reason :security}
                                     "security-revoke")
        (is (thrown? clojure.lang.ExceptionInfo
                     (adapter/authorize-intent!
                      (coordinator/read-kernel-state runtime)
                      (get-in (coordinator/read-kernel-state runtime) [:intents :old-intent])
                      (get-in (coordinator/read-kernel-state runtime) [:grants :old-grant])
                      :emission (inc fence)))))
      (let [events (mapcat :events (journal/read-batches journal 0 nil))]
        (is (every? :event/id events))
        (is (every? #(= 1 (:event/schema %)) events))
        (is (= (count events) (count (set (map :event/id events)))))))))

(deftest paper-effect-failure-and-provider-identity-change
  (let [step (fn [key]
               (fn [context]
                 [(assoc context key true) #(dissoc % key)]))
        failed (paper/execute-effects
                {} [(step :a) (step :b)
                    (fn [_] (throw (ex-info "boom" {})))]
                (constantly true))]
    (is (= :failed (:status failed)))
    (is (= {} (:context failed))))
  (let [before (-> (paper/empty-context)
                   (paper/add-component {:component/id :p1 :provides {:db :same}})
                   (paper/add-component {:component/id :c :requires #{:db}})
                   paper/quiesce)
        after (paper/replace-provider before :p1
                                      {:component/id :p2 :provides {:db :same}})]
    (is (= :p2 (first (get-in after [:components :c :committed :db]))))
    (is (= 2 (count (filter #(= [:activated :c] %) (:log after))))))
  (let [stable (-> (paper/empty-context)
                   (paper/add-component {:component/id :unrelated})
                   (paper/add-component {:component/id :provider
                                         :provides {:service :v1}})
                   (paper/add-component {:component/id :consumer
                                         :requires #{:service}})
                   paper/quiesce)
        log-before (:log stable)
        stable-again (paper/quiesce stable)
        diverted (paper/execute-effects
                  {} [(fn [context]
                        [(assoc context :prepared true) #(dissoc % :prepared)])]
                  #(not (:prepared %)))]
    (is (= log-before (:log stable-again)))
    (is (= :diverted (:status diverted)))
    (is (= {} (:context diverted)))))

(deftest merkle-delta-disk-stores-and-root-gc
  (let [a {:contribution/id :a :target :tools :value {:tool/id :a}}
        b {:contribution/id :b :target :tools :value {:tool/id :b}}
        tree-a (merkle/assoc-leaf merkle/empty-tree :a a)
        tree-ab (merkle/assoc-leaf tree-a :b b)
        tree-b (merkle/dissoc-leaf tree-ab :a)]
    (is (= a (merkle/get-leaf tree-ab :a)))
    (is (not= (:hash tree-a) (:hash tree-ab)))
    (is (= [b] (merkle/leaves tree-b))))
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-store" (make-array FileAttribute 0)))
        roots (root/file-root-store (str directory "/roots"))
        blobs (root/file-blob-store (str directory "/blobs"))
        r1 (root/make-root :state :v1 {:n 1})
        blob-id (root/put-blob! blobs "payload")
        garbage-blob-id (root/put-blob! blobs "garbage")
        r2 (root/make-root :state :v1 {:n 2 :blob blob-id} [(:root/id r1)])
        garbage-root (root/make-root :state :v1 {:n :garbage})]
    (root/put-root! roots r1)
    (root/put-root! roots r2)
    (root/put-root! roots garbage-root)
    (is (= r2 (root/get-root roots (:root/id r2))))
    (is (= "payload" (String. ^bytes (root/get-blob blobs blob-id) "UTF-8")))
    (is (= #{(:root/id garbage-root)}
           (root/gc-file-roots! roots #{(:root/id r2)})))
    (is (= #{blob-id}
           (root/referenced-blob-ids
            (map #(root/get-root roots %)
                 (root/reachable-root-ids roots #{(:root/id r2)})))))
    (is (= #{garbage-blob-id} (root/gc-file-blobs! blobs #{blob-id})))
    (is (nil? (root/get-blob blobs garbage-blob-id))))
  (let [store (root/memory-root-store)
        retained (root/make-root :state :v1 {:retained true})
        garbage (root/make-root :state :v1 {:garbage true})]
    (root/put-root! store retained)
    (root/put-root! store garbage)
    (is (= #{(:root/id garbage)}
           (root/gc-memory-roots! store #{(:root/id retained)})))
    (is (nil? (root/get-root store (:root/id garbage))))))

(deftest journal-torn-tail-compaction-and-schema-migration
  (let [path (.toString (Files/createTempFile
                         "cordure-crash-journal" ".edn"
                         (make-array FileAttribute 0)))
        make-batch (fn [n offset]
                     (let [events
                           [{:event/type :audit/recorded
                             :event/id (keyword (str "e" n))
                             :event/schema 1
                             :record {:audit/type :test/journal :n n}}]]
                       (test-journal-batch (keyword (str "r" n))
                                           offset events n)))
        store (journal/file-journal path)]
    (journal/append-batch! store (make-batch 1 0))
    (spit path "corrupt-tail-without-frame" :append true)
    (let [recovered (journal/file-journal path)]
      (is (= 2 (journal/last-offset recovered)))
      (journal/append-batch! recovered (make-batch 2 2))
      (is (= 4 (journal/last-offset (journal/file-journal path))))
      ;; Without a durable checkpoint anchor, compaction must retain the
      ;; complete contiguous prefix rather than manufacture a non-zero start.
      (is (= 0 (:removed (journal/compact-file-journal! recovered 1
                                                        (constantly false)))))
      (is (= 4 (journal/last-offset (journal/file-journal path)))))
    (is (= {:event/type :old :event/schema 2 :value 2}
           (journal/migrate-event
            {[:old 1] #(-> % (assoc :event/schema 2) (update :value inc))}
            2 {:event/type :old :event/schema 1 :value 1})))))

(deftest coordinator-applies-event-schema-migrations-during-replay
  (let [log (journal/memory-journal)
        old-event {:event/type :audit/recorded :event/id :old-audit
                   :event/schema 0 :record {:audit/type :migrated}}]
    (journal/append-batch!
     log (test-journal-batch :old-request 0 [old-event] {:status :recorded}))
    (let [runtime (coordinator/coordinator
                   log (kernel/initial-state)
                   {[:audit/recorded 0] #(assoc % :event/schema 1)} 1)]
      (is (= [{:audit/type :migrated}]
             (:audit (coordinator/read-kernel-state runtime))))
      (is (kernel/valid-state? (coordinator/read-kernel-state runtime))))))

(deftest begin-run-and-cutover-are-linearized-under-concurrency
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (lifecycle/stage-generation!
     runtime {:generation/id :g2 :build/id (:build/id build)
              :activation-ids #{:a2} :lease-ids #{:lease/shared}}
     [{:activation/id :a2 :generation/id :g2 :kind :entrypoint}]
     "concurrent-g2")
    (let [starts (mapv (fn [n]
                         (future
                           (coordinator/submit-command!
                            runtime {:command/type :run/begin
                                     :run/id (keyword (str "concurrent-run-" n))}
                            (str "concurrent-run-" n))))
                       (range 100))
          cutover (future (lifecycle/cutover! runtime :g2 nil "concurrent-cutover"))]
      (doseq [task starts] @task)
      @cutover
      (let [runs (filter (fn [[id _]] (.startsWith (name id) "concurrent-run-"))
                         (:runs (coordinator/read-kernel-state runtime)))]
        (is (= 100 (count runs)))
        (is (every? #{:g1 :g2} (map (comp :generation/id val) runs)))
        (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))))

(deftest concurrent-command-health-drain-recovery-and-revoke-are-linearized
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime {:command/type :run/begin :run/id :parallel-run}
                                 "parallel-run")
    (doseq [n (range 100)]
      (coordinator/submit-command!
       runtime {:command/type :command/issue :run/id :parallel-run
                :command {:command/id (keyword (str "parallel-command-" n))
                          :command/type :mock :lease-ids #{:lease/shared}}}
       (str "parallel-issue-" n)))
    (doseq [task (shuffle
                  (mapv (fn [n]
                          (future
                            (coordinator/submit-command!
                             runtime {:command/type :command/complete
                                      :command/id
                                      (keyword (str "parallel-command-" n))
                                      :result n}
                             (str "parallel-complete-" n))))
                        (range 100)))]
      @task)
    (record-recovery-source!
     runtime :g1 :a1 :mock :parallel-token
     {:idempotency-key "parallel"})
    (let [plan {:recovery/id :parallel-recovery :generation/id :g1
                :activation/id :a1 :lease-ids #{:lease/shared}
                :recovery/graph {:parallel-token #{}}}
          token {:parallel-token
                 (get-in (coordinator/read-kernel-state runtime)
                         [:recovery-tokens :parallel-token])}
          plan (attach-test-process-parent! runtime plan (:parallel-token token))
          dispatch (trusted-dispatcher runtime {:mock boundary} {})]
      (let [health (future (lifecycle/record-lease-health!
                            runtime :lease/shared :degraded :test "parallel-health"))
            drain (future (lifecycle/drain-generation!
                           runtime :g1 :upgrade "parallel-drain"))]
        @health @drain)
      (let [
          cleanup (future (recovery/execute-recovery!
                           runtime dispatch plan token))]
        @cleanup
        (finish-test-process-parent! runtime plan)
        @(future (coordinator/submit-command!
                  runtime {:command/type :generation/revoke
                           :generation/id :g1 :reason :security}
                  "parallel-revoke"))))
    (let [state (coordinator/read-kernel-state runtime)]
      (is (every? #(= :completed (:status %)) (vals (:commands state))))
      (is (= :completed (get-in state [:recoveries :parallel-recovery :status])))
      (is (= :revoked (get-in state [:generations :g1 :generation/status])))
      (is (kernel/valid-state? state)))))

(deftest drain-timeout-capability-secrets-and-isolated-worker
  (is (= :wait (lifecycle/drain-decision {:in-flight #{:task}} 5 10 :cancel)))
  (is (= :cancel (lifecycle/drain-decision {:in-flight #{:task}} 10 10 :cancel)))
  (let [grant {:constraints {:write-roots #{:candidate}}}
        allowed {:operation :workspace/write
                 :payload {:workspace :candidate :path ["src" "a.clj"]}}
        escaped {:operation :workspace/write
                 :payload {:workspace :candidate :path [".." "secret"]}}]
    (is (= :authorized (capability/authorize-constraints! allowed grant)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (capability/authorize-constraints! escaped grant))))
  (let [resolver (secret/memory-secret-resolver {"secret://key" "actual-secret"}
                                                #{:model})]
    (is (= 13 (secret/with-secret-trusted-host!
               resolver {:secret/ref "secret://key" :required-scope :model}
               :adapter/model count)))
    (is (= [{:secret/ref "secret://key" :required-scope :model
             :trusted-adapter/id :adapter/model
             :action :trusted-host-plaintext-access}]
           (secret/secret-audit resolver)))
    (is (not (.contains (pr-str (secret/secret-audit resolver)) "actual-secret")))
    (is (thrown? clojure.lang.ExceptionInfo
                 (secret/with-secret-trusted-host!
                  resolver {:secret/ref "secret://key" :required-scope :admin}
                  :adapter/model count)))
    (is (not (contains? (ns-publics 'ca.jhuo.cordure.secret) 'with-secret)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (sandbox/eval-form '(identity resolver)
                                    {:resolver resolver} 1000))))
  (let [candidate-source (assoc-in program-form
                                   [:definitions :consumer :handler]
                                   '(fn [x] (+ x 1)))
        changed-source (assoc-in program-form
                                 [:definitions :consumer :handler]
                                 '(fn [x] (+ x 10)))
        candidate-program (program/normalize-program catalog candidate-source)
        changed-program (program/normalize-program catalog changed-source)
        candidate (program/build-artifact
                   catalog (program/validate-ir catalog candidate-program) :sci)
        changed (program/build-artifact
                 catalog (program/validate-ir catalog changed-program) :sci)
        worker (sandbox/start-worker!
                {:classpath (System/getProperty "java.class.path") :memory-mb 96
                 :require-attribution? true :max-output-bytes 4096
                 :catalog-runtime (:catalog-runtime candidate)})]
    (try
      (is (thrown? clojure.lang.ExceptionInfo
                   (sandbox/eval-worker! worker
                                         {:form '(+ x 1) :bindings {:x 2}
                                          :timeout-ms 1000})))
      (is (= {:status :ok :result 3}
             (sandbox/eval-worker! worker
                                   {:form '(+ x 1) :bindings {:x 2}
                                    :timeout-ms 1000 :generation/id :g
                                    :run/id :r :grant/id :grant})))
      (let [entrypoint (get-in candidate
                               [:function-artifacts :consumer :entrypoint])
            evaluation (proposal/sealed-evaluate-worker
                        worker candidate
                        {:generation/id :g :run/id :r :grant/id :grant
                         :policy {:network :none}}
                        [{:id :sealed :component/id :consumer
                          :args [1] :expected 2}])]
        (is (:passed? evaluation))
        (is (canonical/content-id? :evaluation (:evaluation/id evaluation)))
        (is (= (canonical/content-id :function entrypoint)
               (get-in evaluation [:results 0 :artifact/hash])))
        (let [changed-evaluation
              (proposal/sealed-evaluate-worker
               worker changed
               {:generation/id :g :run/id :r :grant/id :grant
                :policy {:network :none}}
               [{:id :sealed :component/id :consumer
                 :args [1] :expected 2}])]
          (is (= 11 (get-in changed-evaluation [:results 0 :actual])))
          (is (not= (get-in evaluation [:results 0 :actual])
                    (get-in changed-evaluation [:results 0 :actual])))))
      (finally (sandbox/stop-worker! worker)))))

(deftest hard-sandbox-constraints-require-an-attesting-launcher
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"does not enforce"
       (sandbox/worker-command {:classpath "src"
                                :constraints {:cpu {:quota 1}
                                              :network {:domains #{"example.test"}}}})))
  (let [command (sandbox/worker-command
                 {:classpath "src"
                  :constraints {:cpu {:quota 1} :filesystem {:read-only? true}
                                :network {:domains #{}} :process-count 1}
                  :launcher {:command-prefix ["sandbox-launcher" "--"]
                             :enforces #{:cpu :filesystem :network
                                         :process-count}}})]
    (is (= ["sandbox-launcher" "--" "java"] (subvec command 0 3)))))

(deftest coordinator-bootstrap-supervisor-dispatches-durable-pending-intents
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1 :fence])
          grant {:grant/id :startup-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:mock/read} :fence fence}
          intent {:intent/id :startup-intent :operation/id :startup-operation
                  :generation/id :g1 :activation/id :a1 :grant/id :startup-grant
                  :domain :production :adapter :mock :operation :mock/read
                  :idempotency-key "startup-operation" :payload {:value 1}
                  :recovery-policy :retain :fence fence}]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "startup-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create :intent intent}
                                   "startup-intent")
      (coordinator/close-coordinator! runtime)
      (let [restarted (coordinator/trusted-coordinator journal [catalog]
                                                       bootstrap-secret)
            report (supervisor/recover-runtime!
                    {:runtime restarted :adapters {:mock boundary}
                     :bootstrap-secret bootstrap-secret
                     :policies {[:mock :mock/read] :read-only}})
            state (coordinator/read-kernel-state restarted)]
        (is (empty? (:errors report)))
        (is (= :succeeded (get-in state [:intents :startup-intent :status])))
        (is (empty? (:pending-intents (:final report))))
        (is (pos? (get-in (inspector/metrics restarted)
                          [:telemetry :timers :replay :count])))))))

(defn- random-kernel-state [actions]
  (let [base (-> (kernel/initial-state)
                 (kernel/evolve {:event/type :lease/acquired
                                 :lease {:lease/id :lease :state :ready
                                         :owner-generations #{:g1 :g2}}})
                 (kernel/evolve {:event/type :generation/staged
                                 :generation {:generation/id :g1
                                              :generation/status :candidate
                                              :activation-ids #{:a1}
                                              :lease-ids #{:lease}}
                                 :activations [{:activation/id :a1
                                                :generation/id :g1}]})
                 (kernel/evolve {:event/type :generation/ready :generation/id :g1})
                 (kernel/evolve {:event/type :generation/activated
                                 :new-generation :g1 :previous-generation nil})
                 (kernel/evolve {:event/type :generation/staged
                                 :generation {:generation/id :g2
                                              :generation/status :candidate
                                              :activation-ids #{:a2}
                                              :lease-ids #{:lease}}
                                 :activations [{:activation/id :a2
                                                :generation/id :g2}]})
                 (kernel/evolve {:event/type :generation/ready :generation/id :g2}))]
    (loop [state base actions actions next-id 0 live [] switched? false]
      (if-let [action (first actions)]
        (case action
          :begin
          (if-let [generation-id (:active-generation state)]
            (let [id (keyword (str "random-run-" next-id))
                  activation-id (first (get-in state [:generations generation-id
                                                      :activation-ids]))]
              (recur (kernel/evolve state
                                    {:event/type :run/begun :run/id id
                                     :generation/id generation-id
                                     :activation/id activation-id
                                     :lease-ids #{:lease}})
                     (next actions) (inc next-id) (conj live id) switched?))
            (recur state (next actions) next-id live switched?))

          :complete
          (if-let [id (first live)]
            (recur (kernel/evolve state {:event/type :run/completed :run/id id
                                         :result :ok})
                   (next actions) next-id (vec (rest live)) switched?)
            (recur state (next actions) next-id live switched?))

          :cutover
          (if switched?
            (recur state (next actions) next-id live switched?)
            (recur (kernel/evolve state
                                  {:event/type :generation/activated
                                   :new-generation :g2 :previous-generation :g1})
                   (next actions) next-id live true))

          (recur state (next actions) next-id live switched?))
        state))))

(defspec random-generation-run-event-sequences-preserve-invariants 100
  (prop/for-all [actions (gen/vector (gen/elements [:begin :complete :cutover])
                                     1 200)]
    (kernel/valid-state? (random-kernel-state actions))))

(deftest two-thousand-event-kernel-soak-preserves-invariants
  (let [actions (take 2000 (cycle [:begin :complete :begin :complete :cutover]))
        state (random-kernel-state actions)]
    (is (kernel/valid-state? state))
    (is (every? #(not= :live (:status %)) (vals (:borrowers state))))))

(deftest thousand-component-add-remove-deltas-do-not-leak-fold-indexes
  (let [contracts {:tools {:fold :unique-map :identity :tool/id :conflict :reject}}
        final-state
        (reduce (fn [state n]
                  (let [owner [:component n]
                        contribution {:contribution/id [:tool n]
                                      :contribution/owner owner :target :tools
                                      :value {:tool/id n}}]
                    (-> state
                        (fold/add-contributions contracts [contribution])
                        (fold/remove-owner contracts owner))))
                (fold/full-refold contracts []) (range 1000))]
    (is (empty? (get-in final-state [:contributions :by-id])))
    (is (empty? (get-in final-state [:contributions :by-owner])))
    (is (empty? (get-in final-state [:target-roots :tools :root/content])))
    (is (= (:hash merkle/empty-tree)
           (get-in final-state [:merkle-roots :tools :hash])))))

(deftest killed-managed-process-is-reconciled-as-orphan-after-restart
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (process-adapter/process-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1 :fence])
          grant {:grant/id :kill-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:process/start} :fence fence}
          intent {:intent/id :kill-intent :operation/id :kill-operation
                  :generation/id :g1 :activation/id :a1 :grant/id :kill-grant
                  :domain :production :adapter :process :operation :process/start
                  :idempotency-key "kill-operation"
                  :payload {:command ["/bin/sh" "-c" "sleep 30"]}
                  :recovery-policy :required :fence fence}
          process {:process/id :kill-process :generation/id :g1 :activation/id :a1
                   :process/type :worker :adapter :process
                   :lease-ids #{:lease/shared} :fence fence}
          dispatch (trusted-dispatcher
                    runtime {:process boundary}
                    {[:process :process/start] :ephemeral})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "kill-grant")
      (let [receipt (lifecycle/start-process! runtime dispatch process intent "kill")
            handle (.get (java.lang.ProcessHandle/of
                          (long (get-in receipt [:result :pid]))))]
        (.destroyForcibly handle)
        (.get (.onExit handle) 5 java.util.concurrent.TimeUnit/SECONDS)
        (coordinator/close-coordinator! runtime)
        (let [restarted (coordinator/trusted-coordinator journal [catalog]
                                                         bootstrap-secret)
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {:process boundary}
                       :bootstrap-secret bootstrap-secret
                       :policies {[:process :process/start] :ephemeral}})]
          (is (empty? (:errors report)))
          (is (= :orphaned (get-in (coordinator/read-kernel-state restarted)
                                   [:processes :kill-process :status])))
          (is (= :released
                 (get-in (coordinator/read-kernel-state restarted)
                         [:borrowers [:process :kill-process] :status]))))))))

(deftest crash-boundaries-recover-active-generation-borrowers-and-pending-intents
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (stage-and-activate! runtime build :g1 :a1)
    (coordinator/submit-command! runtime {:command/type :run/begin :run/id :crash-run}
                                 "crash-run")
    (let [fence (get-in (coordinator/read-kernel-state runtime) [:generations :g1 :fence])
          grant {:grant/id :pending-grant :generation/id :g1 :activation/id :a1
                 :domain :production :operations #{:mock/read} :fence fence}
          intent {:intent/id :pending-intent :operation/id :pending-operation
                  :generation/id :g1 :activation/id :a1 :grant/id :pending-grant
                  :domain :production :adapter :mock :operation :mock/read
                  :idempotency-key "pending" :payload {}
                  :recovery-policy :retain :fence fence}]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "pending-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create :intent intent}
                                   "pending-intent")
      (let [after-intent (coordinator/coordinator journal)]
        (is (= :g1 (:active-generation (coordinator/read-kernel-state after-intent))))
        (is (= :pending (get-in (coordinator/read-kernel-state after-intent)
                                [:intents :pending-intent :status])))
        (is (contains? (kernel/borrowers-of (coordinator/read-kernel-state after-intent)
                                            :g1)
                       [:run :crash-run]))
        (is (kernel/valid-state? (coordinator/read-kernel-state after-intent)))))))

(deftest v03-content-identity-is-verified-on-write-and-read
  (let [root-store (root/memory-root-store)
        value (root/make-root :test :test/v1 {:value 1})
        root-id (root/put-root! root-store value)]
    (swap! (:roots root-store) assoc-in [root-id :root/content :value] 2)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"corrupt"
                          (root/get-root root-store root-id))))
  (let [blob-store (root/memory-blob-store)
        blob-id (root/put-blob! blob-store "original")]
    (swap! (:blobs blob-store) assoc blob-id (.getBytes "tampered" "UTF-8"))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"corrupt"
                          (root/get-blob blob-store blob-id))))
  (let [repo (repository/repository)
        normalized (program/normalize-program catalog program-form)]
    (repository/store-program! repo normalized)
    (swap! (:programs repo) assoc-in [(:program/id normalized) :policies :forged] true)
    (is (thrown? clojure.lang.ExceptionInfo
                 (repository/read-program repo (:program/id normalized))))))

(deftest v03-invalid-admission-never-appends-a-semantic-or-audit-batch
  (let [{:keys [runtime journal build]} (fixture-runtime)
        offset (journal/last-offset journal)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (coordinator/submit-command!
                  runtime
                  {:command/type :generation/stage
                   :generation {:generation/id :duplicate-activation
                                :build/id (:build/id build)
                                :activation-ids #{:same}
                                :lease-ids #{}}
                   :activations [{:activation/id :same
                                  :generation/id :duplicate-activation}
                                 {:activation/id :same
                                  :generation/id :duplicate-activation}]}
                  "duplicate-activation")))
    (is (= offset (journal/last-offset journal)))
    (is (not (contains? (:request-tombstones
                         (coordinator/read-kernel-state runtime))
                        "duplicate-activation")))))

(deftest v03-receipt-hash-and-run-lease-closure-are-admission-guards
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (doseq [lease-id [:g1-only :foreign]]
      (coordinator/submit-command!
       runtime {:command/type :lease/acquire
                :lease {:lease/id lease-id :lease/type :mock :adapter :mock
                        :owner-generations #{} :fence 0}}
       (str "acquire-" (name lease-id))))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :g1-closed :build/id (:build/id build)
                           :activation-ids #{:a1-closed} :lease-ids #{:g1-only}}
              :activations [{:activation/id :a1-closed
                             :generation/id :g1-closed}]}
     "g1-closed")
    (is (thrown? clojure.lang.ExceptionInfo
                 (coordinator/submit-command!
                  runtime {:command/type :run/begin :run/id :cross-lease
                           :generation/id :g1-closed :activation/id :a1-closed
                           :domain :candidate :lease-ids #{:foreign}}
                  "cross-lease")))
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :g1-closed}
                                 "ready-g1-closed")
    (coordinator/submit-command! runtime {:command/type :generation/activate
                                          :generation/id :g1-closed}
                                 "activate-g1-closed")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1-closed :fence])
          grant {:grant/id :hash-grant :generation/id :g1-closed
                 :activation/id :a1-closed :domain :production
                 :operations #{:mock/write} :fence fence}
          intent {:intent/id :hash-intent :operation/id :hash-operation
                  :generation/id :g1-closed :activation/id :a1-closed
                  :grant/id :hash-grant :domain :production :adapter :mock
                  :operation :mock/write :idempotency-key "hash-operation"
                  :payload {:value 1} :recovery-policy :retain :fence fence}]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "hash-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create :intent intent}
                                   "hash-intent")
      (let [receipt (adapter/execute!
                     boundary (get-in (coordinator/read-kernel-state runtime)
                                      [:intents :hash-intent]))
            offset (journal/last-offset journal)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (coordinator/submit-command!
                      runtime {:command/type :receipt/record
                               :receipt (assoc receipt :result {:forged true})}
                      "forged-receipt")))
        (is (= offset (journal/last-offset journal)))))))

(deftest v03-policy-attenuation-cannot-introduce-inner-capabilities
  (is (= {:operations #{:read}
          :nested {:domains #{"safe.example"} :enabled false}
          :max-requests 2}
         (provider/tighten-policy
          {:operations #{:read :write}
           :nested {:domains #{"safe.example"} :enabled true}
           :max-requests 10}
          {:operations #{:read :admin}
           :nested {:domains #{"safe.example" "evil.example"} :enabled false
                    :new-capability true}
           :max-requests 2
           :ambient-authority true}))))

(deftest v03-request-and-event-tombstones-survive-compaction
  (let [path (.toString (Files/createTempFile
                         "cordure-v03-compaction" ".journal"
                         (make-array FileAttribute 0)))
        normalized (program/normalize-program catalog program-form)
        ir (program/validate-ir catalog normalized)
        build (program/build-artifact catalog ir :jvm)
        journal-store (journal/file-journal path)
        runtime (coordinator/trusted-coordinator journal-store [catalog]
                                                 bootstrap-secret)
        request-key "compacted-program"]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register
                                  :program normalized}
                                 request-key)
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "compacted-build")
    (let [checkpoint (coordinator/create-checkpoint!
                      runtime :v03-checkpoint 1)
          old-event-ids (:event-tombstones (:state checkpoint))]
      (journal/compact-file-journal! journal-store (:journal/offset (:state checkpoint))
                                     (constantly false))
      (let [reopened (journal/file-journal path)
            restored (trusted-replayed-runtime reopened checkpoint)
            offset (journal/last-offset reopened)
            reply (coordinator/submit-command!
                   restored {:command/type :program/register :program normalized}
                   request-key)]
        (is (= (:program/id normalized) (:program/id reply)))
        (is (= offset (journal/last-offset reopened)))
        (is (set/subset? old-event-ids
                         (:event-tombstones
                          (coordinator/read-kernel-state restored))))))))

(deftest v03-candidate-timeout-poisons-and-terminates-the-whole-worker
  (let [worker (sandbox/start-worker!
                {:classpath (System/getProperty "java.class.path")
                 :memory-mb 64 :max-output-bytes 4096})]
    (try
      (is (thrown? clojure.lang.ExceptionInfo
                   (sandbox/eval-worker!
                    worker {:form '(loop [] (recur)) :bindings {}
                            :timeout-ms 50 :transport-grace-ms 250})))
      (.waitFor ^Process (:process worker) 2 java.util.concurrent.TimeUnit/SECONDS)
      (is (not (.isAlive ^Process (:process worker))))
      (finally (sandbox/stop-worker! worker)))))

(deftest v03-production-adapter-rejects-candidate-even-without-dispatcher
  (let [production (adapter/production-adapter (adapter/mock-adapter))
        candidate-intent {:intent/id :candidate-bypass
                          :operation/id :candidate-bypass
                          :domain :candidate :idempotency-key "candidate-bypass"
                          :payload {}}]
    (is (thrown? clojure.lang.ExceptionInfo
                 (adapter/execute! production candidate-intent)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (adapter/reconcile! production candidate-intent)))))

(deftest v03-candidate-only-receives-opaque-secret-references
  (let [resolver (secret/memory-secret-resolver
                  {"secret://signing-key" "never-send-this-to-candidate"}
                  #{:signing})
        opaque (secret/issue-opaque-reference!
                resolver {:secret/ref "secret://signing-key"
                          :required-scope :signing}
                :sign-request)
        signature (secret/perform-secret-operation!
                   resolver opaque :hmac-sha256 {:message "payload"})]
    (is (canonical/edn-value? opaque))
    (is (not (.contains (pr-str opaque) "never-send-this-to-candidate")))
    (is (= 64 (count (:digest signature))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (secret/perform-secret-operation!
                  resolver opaque :plaintext {})))))

(deftest v03-fresh-jvm-outbox-crash-matrix-reconciles-with-new-instances
  (doseq [crash-point [:outbox/commit-begun
                       :intent/dispatched
                       :adapter/invoking
                       :adapter/returned
                       :receipt/recorded
                       :outbox/result-recorded]]
    (testing (str "crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-workspace-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [journal-store (journal/file-journal
                             (str (java.io.File. directory "journal.edn")))
              restarted (trusted-replayed-runtime journal-store)
              boundary (workspace-adapter/workspace-adapter
                        (root/file-root-store
                         (str (java.io.File. directory "roots")))
                        (root/file-blob-store
                         (str (java.io.File. directory "blobs")))
                        (str (java.io.File. directory "workspace-heads")))
              report (supervisor/recover-runtime!
                      {:runtime restarted
                       :bootstrap-secret bootstrap-secret
                       :adapters {:workspace boundary}
                       :policies {[:workspace :workspace/write] :recoverable}})
              state (coordinator/read-kernel-state restarted)
              workspace-root
              (root/get-root
               (:store boundary)
               (workspace-adapter/workspace-root boundary :production))]
          (is (empty? (:errors report)))
          (is (= :succeeded (get-in state [:intents :fresh-intent :status])))
          (is (= :committed (get-in state [:outbox :fresh-outbox :status])))
          (is (= {:before true "after" true} (:root/content workspace-root)))
          (is (= 1 (count (filter #(= :fresh-intent (:intent/id %))
                                  (vals (:receipts state))))))
          (is (kernel/valid-state? state)))))))

(deftest v03-fresh-jvm-cutover-is-old-or-new-never-half-published
  (doseq [[crash-point expected-active committed?]
          [[:command/validated :cutover-old false]
           [:journal/appended :cutover-new true]
           [:kernel/state-published :cutover-new true]]]
    (testing (str "cutover crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-cutover-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-cutover-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [journal-store (journal/file-journal
                             (str (java.io.File. directory "journal.edn")))
              restarted (trusted-replayed-runtime journal-store)
              state-before-recovery (coordinator/read-kernel-state restarted)
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {} :policies {}
                       :bootstrap-secret bootstrap-secret})
              state (coordinator/read-kernel-state restarted)]
          (is (= expected-active (:active-generation state-before-recovery)))
          (is (= committed?
                 (contains? (:request-tombstones state-before-recovery)
                            "activate:new")))
          (is (empty? (:errors report)))
          (is (= expected-active (:active-generation state)))
          (is (kernel/valid-state? state)))))))

(deftest v03-fresh-jvm-transition-resumes-to-a-fixed-point
  (doseq [crash-point [:transition/planned
                       :transition/applying
                       :transition/ready
                       :transition/committing
                       :generation/published
                       :transition/committed]]
    (testing (str "Transition crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-transition-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-transition-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [restarted (trusted-replayed-runtime
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {} :policies {}
                       :bootstrap-secret bootstrap-secret})
              state (coordinator/read-kernel-state restarted)]
          (is (empty? (:errors report)))
          (is (empty? (:manual report)))
          (is (= :committed
                 (get-in state [:transitions :fresh-transition :status])))
          (is (= :transition-new (:active-generation state)))
          (is (contains? #{:draining :retained}
                         (get-in state [:generations :transition-old
                                        :generation/status])))
          (is (kernel/valid-state? state)))))))

(deftest v03-fresh-jvm-checkpoint-and-compaction-are-atomic-replacements
  (doseq [[mode crash-point]
          [[:checkpoint :checkpoint/prepared]
           [:checkpoint :checkpoint/published]
           [:compaction :compaction/prepared]
           [:compaction :compaction/published]]]
    (testing (str mode " crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-checkpoint-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-checkpoint-crash"
                     (.getAbsolutePath directory) (name mode)
                     (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [journal-store (journal/file-journal
                             (str (java.io.File. directory "journal.edn")))
              checkpoint-file (str (java.io.File. directory "checkpoint.edn"))
              snapshot (journal/read-checkpoint checkpoint-file)
              restarted (if snapshot
                          (trusted-replayed-runtime journal-store snapshot)
                          (trusted-replayed-runtime journal-store))
              before (coordinator/read-kernel-state restarted)
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {} :policies {}
                       :bootstrap-secret bootstrap-secret})
              state (coordinator/read-kernel-state restarted)]
          (is (= 1 (count (:programs before))))
          (is (= 1 (count (:builds before))))
          (is (= :candidate
                 (get-in before [:generations :checkpoint-generation
                                 :generation/status])))
          (is (contains? (:request-tombstones before) "checkpoint-stage"))
          (is (empty? (:errors report)))
          (is (kernel/valid-state? state)))))))

(deftest v03-fresh-jvm-lease-release-recovery-is-idempotent
  (doseq [crash-point [:lease/release-planned
                       :intent/dispatched
                       :adapter/recovery-invoking
                       :adapter/recovery-returned
                       :receipt/recorded]]
    (testing (str "release crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-release-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-release-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [restarted (trusted-replayed-runtime
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              boundary (workspace-adapter/workspace-adapter
                        (root/file-root-store
                         (str (java.io.File. directory "roots")))
                        (root/file-blob-store
                         (str (java.io.File. directory "blobs")))
                        (str (java.io.File. directory "workspace-heads")))
              report (supervisor/recover-runtime!
                      {:runtime restarted
                       :bootstrap-secret bootstrap-secret
                       :adapters {:workspace boundary}
                       :policies {[:workspace :workspace/write] :recoverable}})
              state (coordinator/read-kernel-state restarted)
              current-root (root/get-root
                            (:store boundary)
                            (workspace-adapter/workspace-root
                             boundary :release-workspace))]
          (is (empty? (:errors report)))
          (is (= :released (get-in state [:leases :workspace-lease :state])))
          (is (= :succeeded (get-in state [:intents :release-intent :status])))
          (is (= {:before true} (:root/content current-root)))
          (is (empty? (kernel/pending-intent-ids state)))
          (is (kernel/valid-state? state)))))))

(deftest v03-fresh-jvm-generation-release-workflow-closes-every-crash-prefix
  (doseq [crash-point [:generation/release-before-plan
                       :generation/release-planned
                       :generation/release-intents-persisted
                       :generation/release-adapter-pending
                       :intent/dispatched
                       :adapter/recovery-invoking
                       :adapter/recovery-returned
                       :receipt/recorded
                       :generation/release-receipt-durable
                       :generation/release-finalizing
                       :generation/released]]
    (testing (str "Generation release crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-generation-release-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-generation-release-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 25 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [log (journal/file-journal
                   (str (java.io.File. directory "journal.edn")))
              restored (coordinator/restore-state log)
              restarted (coordinator/trusted-coordinator
                         log (vec (vals (:trusted-catalogs restored)))
                         bootstrap-secret)
              boundary (workspace-adapter/workspace-adapter
                        (root/file-root-store
                         (str (java.io.File. directory "roots")))
                        (root/file-blob-store
                         (str (java.io.File. directory "blobs")))
                        (str (java.io.File. directory "workspace-heads")))
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {:workspace boundary}
                       :bootstrap-secret bootstrap-secret
                       :policies {[:workspace :workspace/write] :recoverable}
                       :drained-action :release})
              state (coordinator/read-kernel-state restarted)
              current (root/get-root
                       (:store boundary)
                       (workspace-adapter/workspace-root
                        boundary :generation-release))]
          (is (empty? (:errors report)))
          (is (= :released
                 (get-in state [:generations :release-generation
                                :generation/status])))
          (is (= :released
                 (get-in state [:leases :generation-workspace-lease :state])))
          (is (empty? (get-in state
                              [:leases :generation-workspace-lease
                               :owner-generations])))
          (is (= :released
                 (get-in state
                         [:borrowers [:generation-release :release-generation]
                          :status])))
          (is (= {:before true} (:root/content current)))
          (is (empty? (kernel/pending-intent-ids state)))
          (is (kernel/valid-state? state)))))))

(deftest v03-generation-release-survives-three-consecutive-fresh-jvm-crashes
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-generation-release-three-crashes"
                            (make-array FileAttribute 0)))]
    (doseq [crash-point [:generation/release-planned
                         :adapter/recovery-returned
                         :generation/release-finalizing]]
      (let [child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-generation-release-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 25 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))))
    (let [restarted (trusted-replayed-runtime
                     (journal/file-journal
                      (str (java.io.File. directory "journal.edn"))))
          boundary (workspace-adapter/workspace-adapter
                    (root/file-root-store
                     (str (java.io.File. directory "roots")))
                    (root/file-blob-store
                     (str (java.io.File. directory "blobs")))
                    (str (java.io.File. directory "workspace-heads")))
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:workspace boundary}
                   :bootstrap-secret bootstrap-secret
                   :policies {[:workspace :workspace/write] :recoverable}
                   :drained-action :release})
          state (coordinator/read-kernel-state restarted)]
      (is (empty? (:errors report)))
      (is (= :released
             (get-in state [:generations :release-generation
                            :generation/status])))
      (is (= :released
             (get-in state [:leases :generation-workspace-lease :state])))
      (is (kernel/valid-state? state)))))

(deftest v03-fresh-jvm-recovery-dag-resumes-in-order
  (doseq [crash-point [:recovery/planned
                       :recovery/step-invoking
                       :recovery/step-returned
                       :recovery/step-recorded
                       :recovery/completed]]
    (testing (str "Recovery DAG crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-recovery-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-recovery-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [tokens (edn/read-string
                      (slurp (java.io.File. directory "tokens.edn")))
              restarted (trusted-replayed-runtime
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              boundary (workspace-adapter/workspace-adapter
                        (root/file-root-store
                         (str (java.io.File. directory "roots")))
                        (root/file-blob-store
                         (str (java.io.File. directory "blobs")))
                        (str (java.io.File. directory "workspace-heads")))
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {:workspace boundary}
                       :bootstrap-secret bootstrap-secret
                       :policies {} :recovery-tokens tokens})
              state (coordinator/read-kernel-state restarted)]
          (is (empty? (:errors report)))
          (is (= :completed
                 (get-in state [:recoveries :fresh-recovery :status])))
          (is (= #{:step-a :step-b}
                 (set (keys (get-in state
                                    [:recoveries :fresh-recovery
                                     :step-results])))))
          (doseq [workspace-id [:recovery-a :recovery-b]]
            (let [current (root/get-root
                           (:store boundary)
                           (workspace-adapter/workspace-root boundary workspace-id))]
              (is (= {:before true} (:root/content current)))))
          (is (kernel/valid-state? state)))))))

(deftest v03-fresh-jvm-outbox-compensation-converges-exactly-once
  (doseq [crash-point [:outbox/compensation-planned
                       :outbox/compensation-intent-created
                       :intent/dispatched
                       :adapter/invoking
                       :adapter/returned
                       :receipt/recorded
                       :outbox/compensation-recorded]]
    (testing (str "Outbox compensation crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-compensation-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-compensation-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [restarted (trusted-replayed-runtime
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              boundary (file-database/file-database-adapter
                        (str (java.io.File. directory "database.edn")))
              report (supervisor/recover-runtime!
                      {:runtime restarted
                       :bootstrap-secret bootstrap-secret
                       :adapters {:database-file boundary}
                       :policies {[:database-file :database/write]
                                  :recoverable}})
              state (coordinator/read-kernel-state restarted)
              compensation-receipts
              (filter #(= :compensation-intent (:intent/id %))
                      (vals (:receipts state)))]
          (is (empty? (:errors report)))
          (is (= :compensated
                 (get-in state [:outbox :compensated-write :status])))
          (is (= 0 (get-in (file-database/logical-state boundary)
                           [:records :answer])))
          (is (= 1 (count compensation-receipts)))
          (is (= :released
                 (get-in state [:borrowers
                                [:outbox-compensation :compensated-write]
                                :status])))
          (is (empty? (get-in (:final report) [:compensations])))
          (is (kernel/valid-state? state)))))))

(deftest v03-three-consecutive-jvm-crashes-still-converge-compensation
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-consecutive-crashes"
                            (make-array FileAttribute 0)))]
    (doseq [crash-point [:outbox/compensation-planned
                         :adapter/returned
                         :receipt/recorded]]
      (let [child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-compensation-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)) crash-point)))
    (let [restarted (trusted-replayed-runtime
                     (journal/file-journal
                      (str (java.io.File. directory "journal.edn"))))
          boundary (file-database/file-database-adapter
                    (str (java.io.File. directory "database.edn")))
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:database-file boundary}
                   :bootstrap-secret bootstrap-secret
                   :policies {[:database-file :database/write] :recoverable}})
          state (coordinator/read-kernel-state restarted)]
      (is (empty? (:errors report)))
      (is (= :compensated
             (get-in state [:outbox :compensated-write :status])))
      (is (= 0 (get-in (file-database/logical-state boundary)
                       [:records :answer])))
      (is (= 1 (count (filter #(= :compensation-intent (:intent/id %))
                              (vals (:receipts state))))))
      (is (kernel/valid-state? state)))))

(deftest v03-fresh-jvm-file-database-crash-matrix-is-exact
  (doseq [crash-point [:outbox/commit-begun
                       :intent/dispatched
                       :adapter/invoking
                       :adapter/returned
                       :receipt/recorded
                       :outbox/result-recorded]]
    (testing (str "database crash at " crash-point)
      (let [directory (.toFile (Files/createTempDirectory
                                "cordure-database-fresh-jvm"
                                (make-array FileAttribute 0)))
            child (.start
                   (ProcessBuilder.
                    ^java.util.List
                    ["java" "-cp" (System/getProperty "java.class.path")
                     "clojure.main" "-m"
                     "ca.jhuo.cordure.fresh-jvm-workspace-crash"
                     (.getAbsolutePath directory) (subs (str crash-point) 1)
                     "database-file"]))]
        (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
        (is (= 73 (.exitValue child)))
        (let [restarted (trusted-replayed-runtime
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              boundary (file-database/file-database-adapter
                        (str (java.io.File. directory "database.edn")))
              report (supervisor/recover-runtime!
                      {:runtime restarted
                       :bootstrap-secret bootstrap-secret
                       :adapters {:database-file boundary}
                       :policies {[:database-file :database/write]
                                  :recoverable}})
              state (coordinator/read-kernel-state restarted)]
          (is (empty? (:errors report)))
          (is (= :succeeded (get-in state [:intents :fresh-intent :status])))
          (is (= :committed (get-in state [:outbox :fresh-outbox :status])))
          (is (= true (get-in (file-database/logical-state boundary)
                              [:records :after])))
          (is (= 1 (count (filter #(= :fresh-intent (:intent/id %))
                                  (vals (:receipts state))))))
          (is (kernel/valid-state? state)))))))

(deftest v03-fresh-jvm-ownerless-process-is-rejected-before-effect
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-ownerless-process-fresh-jvm"
                            (make-array FileAttribute 0)))
        child (.start
               (doto (ProcessBuilder.
                      ^java.util.List
                      ["java" "-cp" (System/getProperty "java.class.path")
                       "clojure.main" "-m"
                       "ca.jhuo.cordure.fresh-jvm-workspace-crash"
                       (.getAbsolutePath directory) "intent/dispatched"
                       "process"])
                 (.redirectErrorStream true)
                 (.redirectOutput (java.io.File. directory "child.log"))))]
    (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
    ;; The child reaches the real public Outbox path. Kernel admission rejects
    ;; the ownerless Process Intent before dispatch, so the requested crash
    ;; checkpoint is deliberately unreachable.
    (is (= 1 (.exitValue child)))
    (let [restarted (trusted-replayed-runtime
                     (journal/file-journal
                      (str (java.io.File. directory "journal.edn"))))
          state (coordinator/read-kernel-state restarted)
          marker-directory (java.io.File. directory "process-markers")
          pid-file (java.io.File. directory "orphan-process.pid")]
      (is (nil? (get-in state [:intents :fresh-intent])))
      (is (= :pending (get-in state [:outbox :fresh-outbox :status])))
      (is (empty? (filter #(= :fresh-intent (:intent/id %))
                          (vals (:receipts state)))))
      (is (not (.exists pid-file)))
      (is (or (not (.exists marker-directory))
              (empty? (seq (.listFiles marker-directory)))))
      (is (kernel/valid-state? state)))))

(deftest v03-process-identity-survives-adapter-restart-and-rejects-pid-reuse
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-process-marker" (make-array FileAttribute 0)))
        first-adapter (process-adapter/process-adapter (.getAbsolutePath directory))
        intent {:intent/id :durable-process :operation/id :durable-process-op
                :operation :process/start :idempotency-key "durable-process"
                :catalog/id (:catalog/id catalog) :fence 1
                :payload {:command ["sh" "-c" "sleep 10"]}}
        receipt (adapter/execute! first-adapter intent)
        token (:recovery-token receipt)
        identity (get-in receipt [:result :process/identity])
        restarted (process-adapter/process-adapter (.getAbsolutePath directory))]
    (try
      (is (= receipt (:receipt (adapter/reconcile! restarted intent))))
      (is (string? (:start-instant identity)))
      (is (= :conflict
             (:recovery/status (adapter/recover!
                       restarted
                       (assoc-in token [:payload :process/identity :start-instant]
                                 "1900-01-01T00:00:00Z")))))
      (is (.isAlive (.get (java.lang.ProcessHandle/of
                           (long (:pid identity))))))
      (is (= :recovered
             (:recovery/status (adapter/recover! restarted token))))
      (finally
        (adapter/recover! first-adapter token)))))

(deftest v03-durable-broker-route-pins-old-generation-until-request-completes
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (doseq [lease-id [:provider-v1 :provider-v2]]
      (coordinator/submit-command!
       runtime {:command/type :lease/acquire
                :lease {:lease/id lease-id :lease/type :provider :adapter :mock
                        :owner-generations #{} :fence 0}}
       (str "acquire-" (name lease-id)))
      (provider/record-readiness!
       runtime (provider/readiness-receipt
                lease-id :provider/interface-v1 {:health :passing})
       (str "readiness-" (name lease-id))))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :provider-g1 :build/id (:build/id build)
                           :activation-ids #{:provider-a1}
                           :lease-ids #{:provider-v1}}
              :activations [{:activation/id :provider-a1
                             :generation/id :provider-g1}]}
     "provider-g1")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :provider-g1}
                                 "provider-g1-ready")
    (coordinator/submit-command! runtime {:command/type :generation/activate
                                          :generation/id :provider-g1}
                                 "provider-g1-active")
    (let [route-v1 (provider/broker-root
                    {:provider-v1 {:lease/id :provider-v1 :weight 1}})]
      (provider/publish-durable-route! runtime :service :provider-g1 :provider-a1
                                       route-v1 #{:provider-v1} "route-v1")
      (provider/begin-routed-request! runtime :service :in-flight :provider-v1
                                      "route-request"))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :provider-g2 :build/id (:build/id build)
                           :activation-ids #{:provider-a2}
                           :lease-ids #{:provider-v2}}
              :activations [{:activation/id :provider-a2
                             :generation/id :provider-g2}]}
     "provider-g2")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :provider-g2}
                                 "provider-g2-ready")
    (coordinator/submit-command! runtime {:command/type :generation/activate
                                          :generation/id :provider-g2}
                                 "provider-g2-active")
    (let [route-v2 (provider/broker-root
                    {:provider-v2 {:lease/id :provider-v2 :weight 1}})]
      (provider/publish-durable-route! runtime :service :provider-g2 :provider-a2
                                       route-v2 #{:provider-v2} "route-v2"))
    (is (thrown? clojure.lang.ExceptionInfo
                 (coordinator/submit-command! runtime
                                              {:command/type :generation/retain
                                               :generation/id :provider-g1}
                                              "retain-provider-g1-too-soon")))
    (provider/complete-routed-request! runtime :in-flight :ok "route-complete")
    (coordinator/submit-command! runtime {:command/type :generation/retain
                                          :generation/id :provider-g1}
                                 "retain-provider-g1")
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :provider-g2 (get-in state [:broker-routes :service :generation/id])))
      (is (= :retained (get-in state
                               [:generations :provider-g1 :generation/status])))
      (is (= :released (get-in state
                               [:borrowers [:broker-request :in-flight] :status])))
      (is (kernel/valid-state? state))
      (is (pos? (journal/last-offset journal))))
    (coordinator/submit-command!
     runtime {:command/type :broker/request-begin
              :broker/id :service :request/id :manual-timeout
              :lease/id :provider-v2 :deadline 10
              :timeout-policy :manual-reconciliation}
     "manual-timeout-begin")
    (coordinator/submit-command!
     runtime {:command/type :progress/timeout :kind :broker-request
              :id :manual-timeout :now 10}
     "manual-timeout-first")
    (let [after-first (coordinator/read-kernel-state runtime)
          offset (:journal/offset after-first)
          audit-count (count (filter #(= :broker/request-timeout (:audit/type %))
                                     (:audit after-first)))]
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :progress/timeout :kind :broker-request
                             :id :manual-timeout :now 10}
                    "manual-timeout-second")))
      (let [after-second (coordinator/read-kernel-state runtime)]
        (is (= offset (:journal/offset after-second)))
        (is (= offset (journal/last-offset journal)))
        (is (= audit-count
               (count (filter #(= :broker/request-timeout (:audit/type %))
                              (:audit after-second)))))))))

(deftest v03-provider-generation-requires-content-addressed-readiness
  (let [{:keys [runtime journal build]} (fixture-runtime)
        lease-id :unproven-provider]
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id lease-id :lease/type :provider :adapter :mock
                      :owner-generations #{} :fence 0}}
     "unproven-provider")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :readiness-g1 :build/id (:build/id build)
                           :activation-ids #{:readiness-a1}
                           :lease-ids #{lease-id}}
              :activations [{:activation/id :readiness-a1
                             :generation/id :readiness-g1}]}
     "readiness-stage")
    (let [offset (journal/last-offset journal)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :generation/ready
                             :generation/id :readiness-g1}
                    "readiness-missing")))
      (is (= offset (journal/last-offset journal))))
    (let [receipt (provider/readiness-receipt
                   lease-id :provider/interface-v1
                   {:health :passing :schema/version 1})]
      (is (canonical/content-id? :readiness-receipt
                                 (:readiness/receipt-id receipt)))
      (provider/record-readiness! runtime receipt "readiness-record")
      (coordinator/submit-command!
       runtime {:command/type :generation/ready :generation/id :readiness-g1}
       "readiness-ready")
      (is (= receipt (get-in (coordinator/read-kernel-state runtime)
                             [:leases lease-id :readiness/receipt])))
      (is (= :ready (get-in (coordinator/read-kernel-state runtime)
                            [:generations :readiness-g1
                             :generation/status]))))))

(deftest v03-provider-builder-rejects-cycles-and-ambiguous-resolution
  (let [contract {:interface/id :service :interface/version 1}
        cyclic {:left {:provides {:left contract}
                       :requires {:right contract}}
                :right {:provides {:right contract}
                        :requires {:left contract}}}]
    (is (= :binding/dependency-cycle
           (try
             (provider/compile-bindings cyclic
                                        {:left/right :right :right/left :left})
             nil
             (catch clojure.lang.ExceptionInfo error
               (:error/type (ex-data error))))))
    (is (= :binding/selection
           (try
             (provider/compile-bindings
              {:consumer {:requires {:service contract}}
               :one {:provides {:service contract}}
               :two {:provides {:service contract}}}
              {:consumer/service #{:one :two}})
             nil
             (catch clojure.lang.ExceptionInfo error
               (:error/type (ex-data error))))))))

(defspec v03-random-topological-provider-graphs-compile 100
  (prop/for-all [edges (gen/vector gen/boolean 15)]
    (let [nodes (mapv #(keyword (str "provider-node-" %)) (range 6))
          pairs (vec (for [consumer-index (range 6)
                           provider-index (range consumer-index)]
                       [consumer-index provider-index]))
          selected (keep identity
                         (map (fn [edge? pair] (when edge? pair)) edges pairs))
          definitions
          (into {}
                (for [[index node] (map-indexed vector nodes)]
                  [node {:provides {(keyword (str "interface-" index))
                                     {:interface/id (keyword (str "interface-" index))
                                      :interface/version 1}}
                         :requires
                         (into {}
                               (for [[consumer-index provider-index] selected
                                     :when (= index consumer-index)]
                                 (let [interface (keyword
                                                  (str "interface-"
                                                       provider-index))]
                                   [interface {:interface/id interface
                                               :interface/version 1}])))}]))
          wiring
          (into {}
                (for [[consumer-index provider-index] selected]
                  [(keyword (name (nodes consumer-index))
                            (str "interface-" provider-index))
                   (nodes provider-index)]))]
      (= (count selected)
         (count (provider/compile-bindings definitions wiring))))))

(deftest v03-canonical-build-is-a-pure-from-scratch-oracle
  (let [normalized (program/normalize-program catalog program-form)
        contracts {:commands {:fold :unique-map :identity :id}}
        contributions [{:contribution/id :one :contribution/owner :survivor
                        :target :commands :value {:id :one :value 1}}]
        built (equivalence/canonical-build
               normalized {:fold-contracts contracts
                           :contributions contributions
                           :desired-boundary {:workspace {:tree "root"}}}
               (:catalog/id catalog))]
    (is (= (:program/id normalized) (:program/id built)))
    (is (= #{:provider :consumer} (:components built)))
    (is (= :provider (get-in built [:bindings [:consumer :service] :provider])))
    (is (canonical/content-id?
         :root (get-in built [:canonical-roots :commands :root/id])))
    (is (= built (equivalence/canonical-build
                  normalized {:fold-contracts contracts
                              :contributions contributions
                              :desired-boundary {:workspace {:tree "root"}}}
                  (:catalog/id catalog))))))

(deftest v03-progress-ranking-decreases-when-a-run-obligation-closes
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :ranking-g1 :ranking-a1)
    (coordinator/submit-command! runtime {:command/type :run/begin
                                          :run/id :ranking-run}
                                 "ranking-run")
    (let [before (coordinator/read-kernel-state runtime)]
      (is (not (progress/quiescent? before)))
      (is (some #(= :ranking-run (:id %)) (progress/pending-obligations before)))
      (coordinator/submit-command! runtime {:command/type :run/complete
                                            :run/id :ranking-run}
                                   "ranking-complete")
      (let [after (coordinator/read-kernel-state runtime)]
        (is (neg? (compare (progress/ranking-tuple after)
                           (progress/ranking-tuple before))))
        (is (progress/quiescent? after))))))

(deftest v03-explicit-deadlines-drive-obligations-to-finite-exits
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :deadline-g1 :deadline-a1)
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :deadline-run
              :deadline 10 :timeout-policy :cancel}
     "deadline-run")
    (coordinator/submit-command!
     runtime {:command/type :command/issue :run/id :deadline-run
              :command {:command/id :deadline-command
                        :command/type :test/waiting
                        :lease-ids #{} :root-ids #{}
                        :deadline 5
                        :timeout-policy :manual-reconciliation}}
     "deadline-command")
    (let [before (coordinator/read-kernel-state runtime)
          offset (:journal/offset before)]
      (is (empty? (progress/progress-errors before)))
      (is (= [:command]
             (mapv :kind (progress/due-obligations before 5))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :progress/timeout
                             :kind :run :id :deadline-run :now 9}
                    "deadline-too-early")))
      (is (= offset (:journal/offset (coordinator/read-kernel-state runtime))))
      (doseq [command (progress/timeout-commands
                       (coordinator/read-kernel-state runtime) 5)]
        (coordinator/submit-command! runtime command
                                     (str "deadline:" (:kind command) ":"
                                          (:id command))))
      (is (= :manual-reconciliation
             (get-in (coordinator/read-kernel-state runtime)
                     [:commands :deadline-command :status])))
      (doseq [command (progress/timeout-commands
                       (coordinator/read-kernel-state runtime) 10)]
        (coordinator/submit-command! runtime command
                                     (str "deadline:" (:kind command) ":"
                                          (:id command))))
      (let [after (coordinator/read-kernel-state runtime)]
        (is (= :cancelled (get-in after [:runs :deadline-run :status])))
        (is (progress/quiescent? after))
        (is (kernel/valid-state? after))))))

(deftest broker-request-timeout-is-terminal-after-manual-reconciliation
  (let [request-id :manual-timeout-request
        borrower {:status :live
                  :deadline 10
                  :timeout-policy :manual-reconciliation}
        before (-> (kernel/initial-state)
                   (assoc-in [:borrowers [:broker-request request-id]] borrower))
        command {:command/type :progress/timeout
                 :kind :broker-request :id request-id :now 10}
        decision (kernel/decide before command)
        after (reduce kernel/evolve before (:events decision))]
    (is (false? (kernel/pending-obligation?
                 after :broker-request
                 (get-in after [:borrowers [:broker-request request-id]]))))
    (is (empty? (filter #(= request-id (:id %))
                        (progress/pending-obligations after))))
    (is (= 1 (count (filter #(= :broker/request-timeout (:audit/type %))
                            (:audit after)))))
    (let [error (try
                  (kernel/decide after command)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :progress/already-terminal (:error/type (ex-data error))))
      (is (= 1 (count (filter #(= :broker/request-timeout (:audit/type %))
                              (:audit after))))))))

(deftest public-evolve-preserves-invariants-without-persisted-derived-indexes
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :evolve-g :evolve-a)
    (let [state (coordinator/read-kernel-state runtime)
          event (first (:events (kernel/decide state
                                               {:command/type :run/begin
                                                :run/id :evolve-run})))
          actual (kernel/evolve state event)]
      (is (kernel/valid-state? actual))
      (is (contains? (kernel/borrowers-of actual :evolve-g) [:run :evolve-run]))
      (is (not-any? #(contains? actual %)
                    [:borrow-index :lease-owner-index
                     :pending-intent-ids :root-pin-counts]))))
  (is (not (contains? (ns-publics 'ca.jhuo.cordure.kernel) 'evolve-one)))
  (is (not (contains? (ns-publics 'ca.jhuo.cordure.kernel) 'evolve-batch))))

(deftest kernel-public-api-is-an-exact-allowlist
  (is (= '#{assert-recovery-current-authority! borrow-graph borrowers-of
            checkpoint-schema-version command-types decide event-types evolve
            initial-state intent-authority-errors invariant-errors
            late-command-result? pending-intent-ids pending-obligation?
            releasable? replay root-pin-counts special-intent-authority-errors
            special-intent-kinds state-root trusted-workflow-grammar
            trusted-workflow-handler? valid-state? validate-next-state}
         (set (keys (ns-publics 'ca.jhuo.cordure.kernel))))))

(defn- read-source-forms [file]
  (with-open [reader (clojure.lang.LineNumberingPushbackReader. (io/reader file))]
    (loop [forms []]
      (let [form (read {:eof ::eof} reader)]
        (if (= ::eof form) forms (recur (conj forms form)))))))

(defn- named-definition [forms name]
  (some #(when (and (seq? %) (contains? '#{defn defn-} (first %))
                    (= name (second %))) %)
        forms))

(defn- matching-case [form selector]
  (some #(when (and (seq? %) (= 'case (first %)) (= selector (second %))) %)
        (tree-seq coll? seq form)))

(defn- case-branches [case-form]
  (let [clauses (drop 2 case-form)]
    (partition 2 (if (odd? (count clauses)) (butlast clauses) clauses))))

(defn- selector-values [selector]
  (if (keyword? selector) [selector] (filter keyword? selector)))

(defn- namespace-aliases [ns-form]
  (into {}
        (for [clause (drop 2 ns-form)
              :when (and (seq? clause) (= :require (first clause)))
              spec (rest clause)
              :when (vector? spec)
              :let [options (apply hash-map (rest spec))]
              :when (:as options)]
          [(:as options) (first spec)])))

(defn- namespace-source [namespace]
  (str "src/" (-> (str namespace)
                  (str/replace "." "/")
                  (str/replace "-" "_"))
       ".clj"))

(defn- delegated-evolve [branch]
  (some #(when (and (seq? %) (symbol? (first %))
                    (= "evolve" (name (first %)))
                    (namespace (first %)))
           (first %))
        (tree-seq coll? seq branch)))

(defn- event-route-layout []
  (let [forms (read-source-forms "src/ca/jhuo/cordure/kernel.clj")
        aliases (namespace-aliases (first forms))
        main-case (-> (named-definition forms 'evolve-one)
                      (matching-case '(:event/type event)))
        entries (mapcat (fn [[selector branch]]
                          (let [owner (or (delegated-evolve branch) ::main)]
                            (map (fn [event-type] [event-type owner])
                                 (selector-values selector))))
                        (case-branches main-case))
        owners (into {} entries)
        leaf-selectors
        (into {}
              (for [owner (disj (set (vals owners)) ::main)
                    :let [alias (symbol (namespace owner))
                          leaf-ns (get aliases alias)
                          leaf-forms (read-source-forms (namespace-source leaf-ns))
                          leaf-case (-> (named-definition leaf-forms 'evolve)
                                        (matching-case '(:event/type event)))]]
                [owner (when leaf-case
                         (set (mapcat (comp selector-values first)
                                      (case-branches leaf-case))))]))]
    {:entries entries :owners owners :leaf-selectors leaf-selectors}))

(defn- event-route-errors [{:keys [entries owners leaf-selectors]}]
  (let [duplicates (set (for [[event-type frequency] (frequencies (map first entries))
                              :when (not= 1 frequency)]
                          event-type))
        delegated (reduce-kv (fn [result event-type owner]
                               (if (= ::main owner) result
                                   (update result owner (fnil conj #{}) event-type)))
                             {} owners)]
    (vec
     (concat
      (when (seq duplicates) [{:error :duplicate-main-owner :events duplicates}])
      (when-not (= kernel/event-types (set (keys owners)))
        [{:error :main-alphabet-mismatch
          :missing (set/difference kernel/event-types (set (keys owners)))
          :unexpected (set/difference (set (keys owners)) kernel/event-types)}])
      (for [owner (set/union (set (keys delegated)) (set (keys leaf-selectors)))
            :let [routed (get delegated owner #{})
                  selected (get leaf-selectors owner)]
            ;; A leaf without an event-type case is a single-event handler whose
            ;; ownership is closed by the main selector itself.
            :when (if (nil? selected) (not= 1 (count routed))
                      (not= routed selected))]
        {:error :leaf-selector-mismatch :owner owner
         :delegated routed :leaf selected})))))

(deftest journal-and-kernel-evolution-have-exact-event-owners
  (let [layout (event-route-layout)
        delegated-event (first (for [[event-type owner] (:owners layout)
                                     :when (seq (get (:leaf-selectors layout) owner))]
                                 event-type))
        wrong-layout (assoc-in layout [:owners delegated-event] ::main)]
    (is (= kernel/event-types journal/event-types))
    (is (empty? (event-route-errors layout)))
    (is (seq (event-route-errors wrong-layout))
        "the owner Gate must reject a deliberately mis-owned event")
    (doseq [event-type kernel/event-types]
      (let [error (try
                    (kernel/evolve (kernel/initial-state)
                                   {:event/type event-type})
                    nil
                    (catch Throwable throwable throwable))]
        (is (not= :kernel/unknown-event (:error/type (ex-data error)))
            (str "event missing from evolve dispatch: " event-type)))))
  (let [error (try
                (kernel/evolve (kernel/initial-state)
                               {:event/type :kernel.test/unknown})
                nil
                (catch clojure.lang.ExceptionInfo exception exception))]
    (is (= :kernel/unknown-event (:error/type (ex-data error))))))

(deftest progress-kind-inventory-and-bulk-authority-view-are-single-source
  (let [expected #{:run :command :stream :intent :outbox :recovery :release
                   :drain :generation-release :transition :process
                   :broker-request}
        state (-> (kernel/initial-state)
                  (assoc :commands
                         (into {}
                               (for [id (range 1000)]
                                 [id {:command/id id :status :pending}])))
                  (assoc-in [:borrowers [:broker-request :request-1]]
                            {:status :live}))
        calls (atom 0)
        original progress-spec/authority-view]
    (is (= expected (set (map first progress-spec/kind-sources))))
    (is (= :live (:status (progress-spec/record state :broker-request
                                                :request-1))))
    (with-redefs [progress-spec/authority-view
                  (fn [current]
                    (swap! calls inc)
                    (original current))]
      (is (= 1001 (count (progress/pending-obligations state)))))
    (is (= 1 @calls))))

(deftest live-recovery-borrowers-are-a-subset-of-resource-borrowers
  (let [bid [:recovery :borrower-subset]
        live (assoc-in (kernel/initial-state) [:borrowers bid]
                       {:borrower/id bid :borrower/type :recovery :status :live
                        :generation/id :borrowed-generation
                        :lease-ids #{:borrowed-lease} :root-ids #{}})]
    (is (contains? (kernel/borrowers-of live :borrowed-generation) bid))
    (is (contains? (kernel/borrowers-of live :borrowed-lease) bid))
    (is (not (kernel/releasable? live :borrowed-generation)))
    (is (not (kernel/releasable? live :borrowed-lease)))
    (is (kernel/releasable? (assoc-in live [:borrowers bid :status] :released)
                            :borrowed-generation))))

(deftest ^{:mutation/cases
           {:generation/missing-activation :invalid
            :generation/foreign-activation :invalid
            :intent/live-authority-fence :invalid}}
  removed-invariants-remain-covered-by-stronger-validity-projections
  (let [generation {:generation/id :implication-generation
                    :generation/status :candidate
                    :activation-ids #{:implication-activation} :lease-ids #{}}
        activation {:activation/id :implication-activation
                    :generation/id :implication-generation :status :candidate}
        base (-> (kernel/initial-state)
                 (assoc-in [:generations :implication-generation] generation)
                 (assoc-in [:activations :implication-activation] activation))
        missing (update base :activations dissoc :implication-activation)
        foreign (assoc-in base [:activations :implication-activation :generation/id]
                          :other-generation)]
    (is (kernel/valid-state? base))
    (doseq [[case-id mutated]
            {:generation/missing-activation missing
             :generation/foreign-activation foreign}]
      (let [invariants (set (map :invariant (kernel/invariant-errors mutated)))]
        (gate-evidence/mutation-case!
         case-id :invalid (if (kernel/valid-state? mutated) :valid :invalid))
        (is (contains? invariants :generation/activation-closure))
        (is (not (contains? invariants :generation/manifest-consistency))))))
  (let [generation {:generation/id :authority-generation
                    :generation/status :active :activation-ids #{:authority-activation}
                    :lease-ids #{} :fence 1 :catalog/id :catalog}
        activation {:activation/id :authority-activation
                    :generation/id :authority-generation :status :active}
        grant {:grant/id :authority-grant :generation/id :authority-generation
               :activation/id :authority-activation :domain :production
               :fence 1 :catalog/id :catalog :operations #{:test/work}
               :status :active}
        intent {:intent/id :authority-intent :intent/kind :ordinary
                :grant/id :authority-grant :generation/id :authority-generation
                :activation/id :authority-activation :domain :production
                :fence 1 :catalog/id :catalog :operation :test/work
                :status :pending :lease-ids #{} :root-ids #{}}
        state (-> (kernel/initial-state)
                  (assoc-in [:generations :authority-generation] generation)
                  (assoc-in [:activations :authority-activation] activation)
                  (assoc-in [:grants :authority-grant] grant)
                  (assoc-in [:intents :authority-intent] intent)
                  (assoc-in [:borrowers [:intent :authority-intent]]
                            {:status :live :generation/id :authority-generation
                             :activation/id :authority-activation
                             :lease-ids #{} :root-ids #{}}))
        mutated (assoc-in state [:intents :authority-intent :fence] 2)
        invariants (set (map :invariant (kernel/invariant-errors mutated)))]
    (is (kernel/valid-state? state))
    (gate-evidence/mutation-case!
     :intent/live-authority-fence :invalid
     (if (kernel/valid-state? mutated) :valid :invalid))
    (is (contains? invariants :intent/live-authority))
    (is (not (contains? invariants :intent/grant-closure)))))

(deftest ^{:mutation/cases
           {:lease/physical-discriminator-cleared :invalid
            :lease/adapter-substitution :invalid
            :lease/domain-substitution :invalid
            :lease/fence-substitution :invalid
            :lease/record-id-substitution :invalid
            :lease/provenance-substitution :invalid
            :lease/provenance-extension :invalid
            :lease/logical-record-id-substitution :invalid}}
  acquisition-consumption-does-not-depend-on-physical-discriminator
  (let [{:keys [runtime build]} (fixture-runtime)
        lease-id :round3-consumption-lease
        _ (acquire-physical-lease!
           runtime build {:lease/id lease-id :external-ref "round3-consumption"})
        state (coordinator/read-kernel-state runtime)
        receipt-id (get-in state [:leases lease-id :receipt/id])
        provenance (get-in state [:leases lease-id :acquisition/provenance])
        readdress (fn [value]
                    (canonical/with-content-id
                     :lease-acquisition :acquisition/id
                     (dissoc value :acquisition/id)))
        mutations
        {:lease/physical-discriminator-cleared
         (-> state
             (assoc-in [:leases lease-id :lease/type] :logical)
             (update-in [:leases lease-id] dissoc :external-ref :recovery-token))
         :lease/adapter-substitution
         (assoc-in state [:leases lease-id :adapter] :forged-adapter)
         :lease/domain-substitution
         (assoc-in state [:leases lease-id :domain] :forged-domain)
         :lease/fence-substitution
         (update-in state [:leases lease-id :fence] inc)
         :lease/record-id-substitution
         (assoc-in state [:leases lease-id :lease/id] :forged-lease)
         :lease/provenance-substitution
         (assoc-in state [:leases lease-id :acquisition/provenance]
                   (readdress (assoc provenance :adapter :forged-adapter)))
         :lease/provenance-extension
         (assoc-in state [:leases lease-id :acquisition/provenance]
                   (readdress (assoc provenance :schema3/extension true)))
         :lease/logical-record-id-substitution
         (assoc-in (kernel/initial-state) [:leases :logical-lease]
                   {:lease/id :forged-logical-lease :lease/type :logical
                    :state :ready})}]
    (is (kernel/valid-state? state))
    (is (= lease-id (get-in state [:consumed-acquisition-receipts receipt-id])))
    (doseq [[mutation-id mutated] mutations]
      (testing (name mutation-id)
        (gate-evidence/mutation-case!
         mutation-id :invalid
         (if (kernel/valid-state? mutated) :valid :invalid))))))

(deftest table-key-closure-is-scoped-to-process-and-lease
  (let [base (-> (kernel/initial-state)
                 (assoc-in [:generations :g]
                           {:generation/id :g :generation/status :candidate
                            :activation-ids #{:a} :lease-ids #{}})
                 (assoc-in [:activations :a]
                           {:activation/id :a :generation/id :g
                            :status :candidate}))
        activation-id-substitution
        (assoc-in base [:activations :a :activation/id] :different)]
    (is (kernel/valid-state? base))
    (is (kernel/valid-state? activation-id-substitution))
    (is (not-any? #(= :entity/table-key-closure (:invariant %))
                  (kernel/invariant-errors activation-id-substitution))))
  (doseq [[table status-key status id-key]
          [[:generations :generation/status :candidate :generation/id]
           [:activations :status :candidate :activation/id]
           [:grants :status :revoked :grant/id]
           [:intents :status :manual-reconciliation :intent/id]
           [:receipts :status :failed :receipt/id]
           [:outbox :status :discarded :outbox/id]]]
    (let [state (assoc-in (kernel/initial-state) [table :table-key]
                          {id-key :different status-key status})]
      (is (not-any? #(= :entity/table-key-closure (:invariant %))
                    (kernel/invariant-errors state))))))

(deftest ^{:mutation/cases
           {:generation/duplicate-root-role {:root-pin-count 2}}}
  root-pin-counts-preserve-duplicate-generation-root-roles
  (let [state (assoc-in (kernel/initial-state) [:generations :root-role-generation]
                        {:generation/id :root-role-generation
                         :generation/status :active :entrypoint-root :same-root
                         :fact-root :same-root})]
    (gate-evidence/mutation-case!
     :generation/duplicate-root-role {:root-pin-count 2}
     {:root-pin-count (get (kernel/root-pin-counts state) :same-root)})))

(deftest ^{:mutation/cases
           {:lease/malformed-token-error-order
            {:error/type :recovery/runtime-artifact-ambiguous}}}
  malformed-lease-recovery-token-preserves-public-error-order
  (let [error (try
                (kernel/decide
                 (kernel/initial-state)
                 {:command/type :lease/acquire
                  :lease {:lease/id :malformed-token
                          :recovery-token {:catalog/id :unknown}}})
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (gate-evidence/mutation-case!
     :lease/malformed-token-error-order
     {:error/type :recovery/runtime-artifact-ambiguous}
     (select-keys (ex-data error) [:error/type]))))

(deftest every-progress-kind-has-pending-and-timeout-evolution-routing
  (let [obligation {:deadline 1 :timeout-policy :manual-reconciliation}
        state (-> (kernel/initial-state)
                  (assoc-in [:runs :timeout-run]
                            (assoc obligation :status :running))
                  (assoc-in [:commands :timeout-command]
                            (assoc obligation :status :pending))
                  (assoc-in [:streams :timeout-stream]
                            (assoc obligation :status :open))
                  (assoc-in [:intents :timeout-intent]
                            (assoc obligation :status :pending))
                  (assoc-in [:outbox :timeout-outbox]
                            (assoc obligation :status :pending))
                  (assoc-in [:recoveries :timeout-recovery]
                            (assoc obligation :status :pending))
                  (assoc-in [:leases :timeout-release]
                            (assoc obligation :state :releasing))
                  (assoc-in [:generations :timeout-drain]
                            (assoc obligation :generation/status :draining
                                   :activation-ids #{}))
                  (assoc-in [:generation-releases :timeout-generation-release]
                            (assoc obligation :status :in-progress
                                   :obligations {}))
                  (assoc-in [:generations :timeout-generation-release]
                            {:activation-ids #{}})
                  (assoc-in [:transitions :timeout-transition]
                            (assoc obligation :status :planning))
                  (assoc-in [:processes :timeout-process]
                            (assoc obligation :status :planned))
                  (assoc-in [:borrowers [:broker-request :timeout-broker]]
                            (assoc obligation :status :live)))
        ids {:run :timeout-run :command :timeout-command
             :stream :timeout-stream :intent :timeout-intent
             :outbox :timeout-outbox :recovery :timeout-recovery
             :release :timeout-release :drain :timeout-drain
             :generation-release :timeout-generation-release
             :transition :timeout-transition :process :timeout-process
             :broker-request :timeout-broker}]
    (is (= (set (keys ids)) (set (map first progress-spec/kind-sources))))
    (doseq [[kind id] ids
            :let [record (progress-spec/record state kind id)
                  decision (kernel/decide
                            state {:command/type :progress/timeout
                                   :kind kind :id id :now 1})
                  timeout-event (first (:events decision))
                  after (kernel/evolve state timeout-event)]]
      (is (kernel/pending-obligation? state kind record) (str kind))
      (is (= :progress/timed-out (:event/type timeout-event)) (str kind))
      (is (not (kernel/pending-obligation?
                after kind (progress-spec/record after kind id)))
          (str kind)))))

(deftest terminal-ordinary-intents-skip-live-authority-validation
  (let [calls (atom 0)
        intents (into {}
                      (for [n (range 1000)
                            :let [id (keyword (str "terminal-intent-" n))]]
                        [id {:intent/id id
                             :intent/kind :ordinary
                             :status :completed}]))
        state (assoc (kernel/initial-state) :intents intents)]
    (with-redefs [kernel/intent-authority-errors
                  (fn [& _]
                    (swap! calls inc)
                    [])]
      (kernel/invariant-errors state))
    (is (zero? @calls))))

(deftest v03-progress-contract-is-an-explicit-hard-gate
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :no-deadline-g1 :no-deadline-a1)
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin
                                  :run/id :unbounded-run}
                                 "unbounded-run")
    (is (= :missing-finite-exit
           (:progress/error
            (first (progress/progress-errors
                    (coordinator/read-kernel-state runtime))))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (progress/assert-finite-exits!
                  (coordinator/read-kernel-state runtime))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (supervisor/recover-runtime!
                  {:runtime runtime :adapters {} :policies {}
                   :bootstrap-secret bootstrap-secret
                   :require-progress-contract? true})))))

(deftest v03-production-startup-keeps-progress-gate-on-future-admissions
  (let [{:keys [runtime]}
        (supervisor/start-runtime! {:journal (journal/memory-journal)
                                    :adapters {} :policies {}
                                    :bootstrap-secret bootstrap-secret
                                    :trusted-catalogs [catalog]})
        normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register
                                  :program normalized}
                                 "strict-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "strict-build")
    (stage-and-activate! runtime build :strict-g1 :strict-a1)
    (let [offset (:journal/offset (coordinator/read-kernel-state runtime))]
      (is (thrown? clojure.lang.ExceptionInfo
                   (coordinator/submit-command!
                    runtime {:command/type :run/begin :run/id :unbounded-production}
                    "unbounded-production")))
      (is (= offset (:journal/offset (coordinator/read-kernel-state runtime))))
      (coordinator/submit-command!
       runtime {:command/type :run/begin :run/id :bounded-production
                :deadline 10 :timeout-policy :cancel}
       "bounded-production")
      (is (= :running (get-in (coordinator/read-kernel-state runtime)
                              [:runs :bounded-production :status]))))))

(deftest v03-finite-fair-workflow-state-space-is-exhausted
  (let [model {:prepare {:depends-on #{} :retry/remaining 1 :retry/max 1
                         :work/budget 3 :handler/key :prepare
                         :deadline 2 :timeout-policy :cancel}
               :publish {:depends-on #{:prepare} :retry/remaining 2 :retry/max 2
                         :work/budget 2 :handler/key :publish
                         :deadline 4 :timeout-policy :manual-reconciliation}
               :drain {:depends-on #{:publish} :retry/remaining 1 :retry/max 1
                       :work/budget 1 :handler/key :drain
                       :deadline 6 :timeout-policy :revoke}}
        result (progress/explore-finite-workflows
                model {:initial-now 0 :max-states 100000})]
    (is (pos? (:states result)))
    (is (pos? (:terminal-states result)))
    (is (empty? (:dead-ends result)))
    (is (empty? (:ranking-violations result)))
    (is (false? (boolean (:truncated? result))))
    (is (< (:states result) (:max-states result)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (progress/explore-finite-workflows
                  {:a {:depends-on #{:b} :retry/remaining 0 :retry/max 0
                       :work/budget 1 :handler/key :a
                       :deadline 1 :timeout-policy :cancel}
                   :b {:depends-on #{:a} :retry/remaining 0 :retry/max 0
                       :work/budget 1 :handler/key :b
                       :deadline 1 :timeout-policy :cancel}}
                  {:max-states 100})))))

(deftest spawning-workflows-consume-reserved-production-potential
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :spawn-g :spawn-a)
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :spawn-run
              :deadline 50 :timeout-policy :cancel}
     "spawn-run")
    (coordinator/submit-command!
     runtime {:command/type :command/issue :run/id :spawn-run
              :command {:command/id :spawn-command :command/type :mock/write
                        :lease-ids #{} :root-ids #{}
                        :deadline 40 :timeout-policy :manual-reconciliation}}
     "spawn-command")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :spawn-g :fence])
          grant {:grant/id :spawn-grant :generation/id :spawn-g
                 :activation/id :spawn-a :domain :production
                 :operations #{:mock/write} :fence fence}
          intent {:intent/id :spawn-intent :operation/id :spawn-operation
                  :generation/id :spawn-g :activation/id :spawn-a
                  :grant/id :spawn-grant :domain :production :fence fence
                  :adapter :mock :operation :mock/write
                  :idempotency-key "spawn" :payload {}
                  :parent-borrower/id [:command :spawn-command]
                  :deadline 30 :timeout-policy :manual-reconciliation}
          before (progress/workflow-ranking
                  (coordinator/read-kernel-state runtime)
                  [:command :spawn-command])]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "spawn-grant")
      (coordinator/submit-command! runtime
                                   {:command/type :intent/create :intent intent}
                                   "spawn-intent")
      (is (neg? (compare
                 (progress/workflow-ranking
                  (coordinator/read-kernel-state runtime)
                  [:command :spawn-command])
                 before))))
    (coordinator/submit-command!
     runtime {:command/type :outbox/stage
              :outbox {:outbox/id :spawn-outbox :run/id :spawn-run
                       :lease-ids #{} :deadline 40
                       :timeout-policy :manual-reconciliation}}
     "spawn-outbox")
    (let [before (progress/workflow-ranking
                  (coordinator/read-kernel-state runtime)
                  [:outbox-commit :spawn-outbox])
          fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :spawn-g :fence])]
      (coordinator/submit-command!
       runtime {:command/type :outbox/begin-commit :outbox/id :spawn-outbox
                :intent {:intent/id :spawn-outbox-intent
                         :operation/id :spawn-outbox-operation
                         :grant/id :spawn-grant :generation/id :spawn-g
                         :activation/id :spawn-a :domain :production :fence fence
                         :operation :mock/write :adapter :mock
                         :idempotency-key "spawn-outbox" :payload {}
                         :deadline 30
                         :timeout-policy :manual-reconciliation}}
       "spawn-outbox-begin")
      (is (neg? (compare
                 (progress/workflow-ranking
                  (coordinator/read-kernel-state runtime)
                  [:outbox-commit :spawn-outbox])
                 before))))))

(deftest production-work-grammar-rejects-caller-fuel-and-strictly-charges-spawns
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :grammar-g :grammar-a)
    (let [offset (:journal/offset (coordinator/read-kernel-state runtime))]
      (is (= :progress/workflow-control-forbidden
             (:error/type
              (ex-data
               (try
                 (coordinator/submit-command!
                  runtime {:command/type :run/begin :run/id :forged-budget-run
                           :work-budget 1000000
                           :deadline 50 :timeout-policy :cancel}
                  "forged-budget-run")
                 (catch clojure.lang.ExceptionInfo error error))))))
      (is (= offset (:journal/offset (coordinator/read-kernel-state runtime)))))
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :grammar-run
              :deadline 50 :timeout-policy :cancel}
     "grammar-run")
    (let [before (coordinator/read-kernel-state runtime)]
      (coordinator/submit-command!
       runtime {:command/type :command/issue :run/id :grammar-run
                :command {:command/id :grammar-command
                          :command/type :mock/write
                          :lease-ids #{} :root-ids #{}
                          :deadline 40
                          :timeout-policy :manual-reconciliation}}
       "grammar-command")
      (let [after (coordinator/read-kernel-state runtime)
            command (get-in after [:commands :grammar-command])]
        (is (neg? (compare (progress/ranking-tuple after)
                           (progress/ranking-tuple before))))
        (is (= (select-keys (get kernel/trusted-workflow-grammar :command)
                            [:work-budget :handler/key :handler/version])
               (select-keys command
                            [:work-budget :handler/key :handler/version])))))
    (let [state (coordinator/read-kernel-state runtime)
          fence (get-in state [:generations :grammar-g :fence])
          grant {:grant/id :grammar-grant :generation/id :grammar-g
                 :activation/id :grammar-a :domain :production
                 :operations #{:mock/write} :fence fence}]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "grammar-grant")
      (let [intent {:intent/id :forged-budget-intent
                    :operation/id :forged-budget-operation
                    :generation/id :grammar-g :activation/id :grammar-a
                    :grant/id :grammar-grant :domain :production :fence fence
                    :adapter :mock :operation :mock/write
                    :idempotency-key "forged-budget" :payload {}
                    :parent-borrower/id [:command :grammar-command]
                    :work-budget 1000000
                    :deadline 30 :timeout-policy :manual-reconciliation}
            offset (:journal/offset (coordinator/read-kernel-state runtime))]
        (is (= :progress/workflow-control-forbidden
               (:error/type
                (ex-data
                 (try
                   (coordinator/submit-command!
                    runtime {:command/type :intent/create :intent intent}
                    "forged-budget-intent")
                   (catch clojure.lang.ExceptionInfo error error))))))
        (is (= offset (:journal/offset (coordinator/read-kernel-state runtime))))))))


(deftest generation-multi-lease-release-consumes-reserved-potential
  (let [{:keys [runtime build]} (fixture-runtime)
        lease-ids #{:spawn/release-a :spawn/release-b}]
    (doseq [lease-id lease-ids]
      (coordinator/submit-command!
       runtime {:command/type :lease/acquire
                :lease {:lease/id lease-id :lease/type :logical
                        :adapter :mock :owner-generations #{} :fence 0}}
       (str "spawn-release-acquire:" lease-id)))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :spawn-release-g
                           :build/id (:build/id build)
                           :activation-ids #{:spawn-release-a}
                           :lease-ids lease-ids}
              :activations [{:activation/id :spawn-release-a
                             :generation/id :spawn-release-g}]}
     "spawn-release-stage")
    (doseq [[type key] [[:generation/ready "spawn-release-ready"]
                        [:generation/activate "spawn-release-active"]
                        [:generation/drain "spawn-release-drain"]]]
      (coordinator/submit-command!
       runtime {:command/type type :generation/id :spawn-release-g
                :deadline 20 :timeout-policy :manual-reconciliation} key))
    (let [before (progress/workflow-ranking
                  (coordinator/read-kernel-state runtime)
                  [:generation-release :spawn-release-g])]
      (release-generation-continuation!
       runtime nil :spawn-release-g {} "spawn-release-plan"
       {:source :generation-drain :generation/id :spawn-release-g})
      (is (neg? (compare
                 (progress/workflow-ranking
                  (coordinator/read-kernel-state runtime)
                  [:generation-release :spawn-release-g])
                 before)))
      (is (= :released (get-in (coordinator/read-kernel-state runtime)
                               [:generations :spawn-release-g
                                :generation/status]))))))

(deftest spawning-explorer-rejects-unbounded-work-and-explores-restart-stutters
  (let [leaf (fn [id]
               {:depends-on #{} :retry/remaining 0 :retry/max 0
                :work/budget 1 :handler/key id :deadline 3
                :timeout-policy :manual-reconciliation})
        model {:parent {:depends-on #{} :retry/remaining 1 :retry/max 1
                        :work/budget 4 :handler/key :parent :deadline 5
                        :timeout-policy :manual-reconciliation
                        :spawn {:child-a (leaf :child-a)
                                :child-b (leaf :child-b)}}}
        result (progress/explore-finite-workflows
                model {:initial-now 0 :max-states 10000})]
    (is (pos? (:terminal-states result)))
    (is (pos? (:restart-stutters result)))
    (is (empty? (:ranking-violations result)))
    (doseq [bad
            [{:bad {:depends-on #{} :retry/remaining :unbounded :retry/max 1
                    :work/budget 1 :handler/key :bad :deadline 1
                    :timeout-policy :cancel}}
             {:bad {:depends-on #{} :retry/remaining 0 :retry/max 0
                    :work/budget 2 :handler/key :bad :deadline 1
                    :timeout-policy :cancel :spawn/repeat? true}}
             {:bad {:depends-on #{} :retry/remaining 0 :retry/max 0
                    :work/budget 1 :deadline 1 :timeout-policy :cancel}}]]
      (is (= :progress/invalid-abstract-model
             (:error/type
              (ex-data
               (try (progress/explore-finite-workflows bad {:max-states 10})
                    (catch clojure.lang.ExceptionInfo e e)))))))))

(deftest logical-time-driver-submits-due-timeouts
  (let [{:keys [runtime build]} (fixture-runtime)
        clock (atom 0)]
    (stage-and-activate! runtime build :driver-g :driver-a)
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :driver-run
              :deadline 5 :timeout-policy :cancel}
     "driver-run")
    (let [driver (supervisor/start-logical-time-driver!
                  runtime #(deref clock) {:poll-ms 5})]
      (try
        (reset! clock 5)
        (loop [remaining 100]
          (when (and (pos? remaining)
                     (= :running (get-in (coordinator/read-kernel-state runtime)
                                         [:runs :driver-run :status])))
            (Thread/sleep 5)
            (recur (dec remaining))))
        (is (= :cancelled (get-in (coordinator/read-kernel-state runtime)
                                  [:runs :driver-run :status])))
        (finally (supervisor/stop-logical-time-driver! driver))))))

(deftest physical-process-timeout-keeps-its-protecting-borrower
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :timeout-process-g :timeout-process-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :timeout-process-g :fence])
          grant {:grant/id :timeout-process-grant
                 :generation/id :timeout-process-g
                 :activation/id :timeout-process-a :domain :production
                 :operations #{:process/start} :fence fence}
          intent {:intent/id :timeout-process-intent
                  :operation/id :timeout-process-operation
                  :generation/id :timeout-process-g
                  :activation/id :timeout-process-a
                  :grant/id :timeout-process-grant :domain :production
                  :adapter :mock :operation :process/start
                  :idempotency-key "timeout-process" :payload {}
                  :recovery-policy :required :fence fence}
          dispatch (trusted-dispatcher runtime {:mock boundary}
                                               {[:mock :process/start]
                                                :recoverable})]
      (coordinator/submit-command!
       runtime {:command/type :grant/register :grant grant}
       "timeout-process-grant")
      (lifecycle/start-process!
       runtime dispatch
       {:process/id :timeout-process
        :generation/id :timeout-process-g
        :activation/id :timeout-process-a
        :lease-ids #{:lease/shared} :root-ids #{}
        :deadline 1 :timeout-policy :cancel}
       intent "timeout-process")
      (lifecycle/begin-process-drain! runtime :timeout-process
                                      "timeout-process-drain"))
    (coordinator/submit-command!
     runtime {:command/type :progress/timeout :kind :process
              :id :timeout-process :now 1}
     "timeout-process-fire")
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :manual-reconciliation
             (get-in state [:processes :timeout-process :status])))
      (is (= :released
             (get-in state [:borrowers [:process :timeout-process] :status])))
      (is (empty? (kernel/borrowers-of state :lease/shared)))
      (is (kernel/valid-state? state)))))

(deftest v03-file-database-restarts-reconciles-fences-and-compensates
  (let [path (.toString (Files/createTempFile
                         "cordure-database" ".edn" (make-array FileAttribute 0)))
        _ (Files/deleteIfExists (.toPath (java.io.File. path)))
        intent {:intent/id :database-write :operation/id :database-write-op
                :operation :database/write :idempotency-key "database-write"
                :catalog/id (:catalog/id catalog) :fence 5
                :payload {:key :answer :value 42}}
        first-adapter (file-database/file-database-adapter path)
        receipt (adapter/execute! first-adapter intent)
        restarted (file-database/file-database-adapter path)]
    (is (= receipt (:receipt (adapter/reconcile! restarted intent))))
      (is (= 42 (get-in (adapter/inspect! restarted (:external-ref receipt))
                        [:observation :value])))
    (is (= {:schema/version 1 :writer-fence 5 :records {:answer 42}}
           (file-database/logical-state restarted)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (adapter/execute! restarted
                                   (assoc intent :intent/id :stale
                                          :operation/id :stale-op
                                          :idempotency-key "stale" :fence 4))))
    (is (= :recovered
           (:recovery/status
            (adapter/recover! restarted (:recovery-token receipt)))))
    (is (= {} (:records (file-database/logical-state
                         (file-database/file-database-adapter path)))))))

(deftest v03-independent-command-completions-commute-under-k-equivalence
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :commute-g1 :commute-a1)
    (coordinator/submit-command! runtime {:command/type :run/begin
                                          :run/id :commute-run}
                                 "commute-run")
    (doseq [command-id [:left :right]]
      (coordinator/submit-command!
       runtime {:command/type :command/issue :run/id :commute-run
                :command {:command/id command-id :command/type :pure/work
                          :lease-ids #{:lease/shared}}}
       (str "issue-" (name command-id))))
    (let [base (coordinator/read-kernel-state runtime)
          finish (fn [state order]
                   (reduce (fn [current command-id]
                             (reduce kernel/evolve current
                                     (:events (kernel/decide
                                               current
                                               {:command/type :command/complete
                                                :command/id command-id
                                                :result {:command command-id}}))))
                           state order))
          left-first (finish base [:left :right])
          right-first (finish base [:right :left])]
      (is (equivalence/k-equivalent? left-first right-first))
      (is (= (progress/ranking-tuple left-first)
             (progress/ranking-tuple right-first)))
      (is (kernel/valid-state? left-first))
      (is (kernel/valid-state? right-first)))))

(defspec v03-independent-command-and-receipt-permutations-commute 75
  (prop/for-all [order (gen/shuffle
                        [[:command :permutation-command-0]
                         [:command :permutation-command-1]
                         [:command :permutation-command-2]
                         [:receipt :permutation-intent-0]
                         [:receipt :permutation-intent-1]
                         [:receipt :permutation-intent-2]])]
    (let [{:keys [runtime build]} (fixture-runtime)
          _ (stage-and-activate! runtime build
                                 :permutation-generation
                                 :permutation-activation)
          _ (coordinator/submit-command!
             runtime {:command/type :run/begin :run/id :permutation-run}
             "permutation-run")
          fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :permutation-generation :fence])
          grant {:grant/id :permutation-grant
                 :generation/id :permutation-generation
                 :activation/id :permutation-activation
                 :domain :production :operations #{:permutation/work}
                 :fence fence}
          _ (coordinator/submit-command! runtime
                                         {:command/type :grant/register
                                          :grant grant}
                                         "permutation-grant")
          _ (doseq [index (range 3)]
              (coordinator/submit-command!
               runtime {:command/type :command/issue :run/id :permutation-run
                        :command {:command/id
                                  (keyword (str "permutation-command-" index))
                                  :command/type :permutation/work
                                  :lease-ids #{} :root-ids #{}}}
               (str "permutation-command:" index))
              (coordinator/submit-command!
               runtime {:command/type :intent/create
                        :intent {:intent/id
                                 (keyword (str "permutation-intent-" index))
                                 :operation/id
                                 (keyword (str "permutation-operation-" index))
                                 :generation/id :permutation-generation
                                 :activation/id :permutation-activation
                                 :grant/id :permutation-grant :domain :production
                                 :adapter :mock :operation :permutation/work
                                 :idempotency-key (str "permutation-" index)
                                 :payload {:index index}
                                 :recovery-policy :retain :fence fence}}
               (str "permutation-intent:" index)))
          base (coordinator/read-kernel-state runtime)
          command-for
          (fn [[kind id]]
            (if (= :command kind)
              {:command/type :command/complete :command/id id :result :ok}
              (let [index (Long/parseLong (str (last (name id))))
                    semantic {:intent/id id
                              :operation/id
                              (keyword (str "permutation-operation-" index))
                              :status :succeeded}]
                {:command/type :receipt/record
                 :receipt/trusted-boundary? true
                 :receipt (canonical/with-content-id
                           :receipt :receipt/id semantic)})))
          apply-order
          (fn [actions]
            (reduce (fn [state action]
                      (let [command (command-for action)]
                        (reduce kernel/evolve state
                                (:events (kernel/decide state command)))))
                    base actions))
          canonical-order [[:command :permutation-command-0]
                           [:command :permutation-command-1]
                           [:command :permutation-command-2]
                           [:receipt :permutation-intent-0]
                           [:receipt :permutation-intent-1]
                           [:receipt :permutation-intent-2]]
          expected (apply-order canonical-order)
          actual (apply-order order)]
      (and (equivalence/k-equivalent? expected actual)
           (kernel/valid-state? actual)))))

(defn- exercise-legal-command-inventory! []
  (let [normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)
        runtime (coordinator/trusted-coordinator (journal/memory-journal)
                                                 [catalog] bootstrap-secret)
        seen (atom #{})
        submit! (fn [command key]
                  (swap! seen conj (:command/type command))
                  (coordinator/submit-command! runtime command key))
        stage! (fn [generation-id activation-id lease-ids key]
                 (submit! {:command/type :generation/stage
                           :generation {:generation/id generation-id
                                        :build/id (:build/id build)
                                        :activation-ids #{activation-id}
                                        :lease-ids (set lease-ids)}
                           :activations [{:activation/id activation-id
                                          :generation/id generation-id}]}
                          key))
        receipt (fn [intent-id operation-id status extra]
                  (canonical/with-content-id
                   :receipt :receipt/id
                   (merge {:intent/id intent-id :operation/id operation-id
                           :status status}
                          extra)))]
    (submit! {:command/type :audit/record :record {:audit/type :inventory}}
             "inventory-audit")
    (submit! {:command/type :program/register :program normalized}
             "inventory-program")
    (submit! {:command/type :build/register :build build} "inventory-build")
    (doseq [lease [{:lease/id :inventory-shared :lease/type :logical
                    :adapter :mock :owner-generations #{} :fence 0}
                   {:lease/id :inventory-virtual-release :lease/type :logical
                    :adapter :mock :owner-generations #{} :fence 0}
                   {:lease/id :inventory-provider :lease/type :provider
                    :adapter :mock :owner-generations #{} :fence 0}]]
      (submit! {:command/type :lease/acquire :lease lease}
               (str "inventory-lease:" (:lease/id lease))))
    (acquire-physical-lease!
     runtime build {:lease/id :inventory-generation-physical
                    :external-ref "mock:inventory-generation-physical"})
    (submit! {:command/type :lease/release
              :lease/id :inventory-virtual-release}
             "inventory-virtual-release")
    (submit! {:command/type :lease/readiness-record
              :lease/id :inventory-provider
              :receipt (provider/readiness-receipt
                        :inventory-provider :inventory/interface
                        {:health :passing})}
             "inventory-readiness")
    (submit! {:command/type :lease/health :lease/id :inventory-provider
              :to :degraded :reason :inventory} "inventory-health-degraded")
    (submit! {:command/type :lease/health :lease/id :inventory-provider
              :to :ready :reason :inventory} "inventory-health-ready")

    (stage! :inventory-main :inventory-main-activation
            #{:inventory-shared} "inventory-main-stage")
    (submit! {:command/type :generation/ready
              :generation/id :inventory-main} "inventory-main-ready")
    (submit! {:command/type :generation/activate
              :generation/id :inventory-main} "inventory-main-activate")
    (submit! {:command/type :transition/plan
              :transition {:transition/id :inventory-transition
                           :transition/type :inventory}}
             "inventory-transition-plan")
    (submit! {:command/type :transition/change-status
              :transition/id :inventory-transition :status :applying}
             "inventory-transition-applying")
    (doseq [[run-id terminal]
            [[:inventory-completed-run :complete]
             [:inventory-cancelled-run :cancel]
             [:inventory-work-run nil]]]
      (submit! {:command/type :run/begin :run/id run-id}
               (str "inventory-run:" run-id))
      (case terminal
        :complete (submit! {:command/type :run/complete :run/id run-id
                            :result :ok}
                           "inventory-run-complete")
        :cancel (submit! {:command/type :run/cancel :run/id run-id
                          :reason :inventory}
                         "inventory-run-cancel")
        nil))
    (doseq [[command-id terminal]
            [[:inventory-command-complete :complete]
             [:inventory-command-cancel :cancel]
             [:inventory-command-manual :manual]]]
      (submit! {:command/type :command/issue :run/id :inventory-work-run
                :command {:command/id command-id :command/type :inventory/work
                          :lease-ids #{} :root-ids #{}}}
               (str "inventory-command:" command-id))
      (case terminal
        :complete (submit! {:command/type :command/complete
                            :command/id command-id :result :ok}
                           "inventory-command-complete")
        :cancel (submit! {:command/type :command/cancel
                          :command/id command-id :reason :inventory}
                         "inventory-command-cancel")
        :manual (submit! {:command/type :command/manual
                          :command/id command-id :reason :inventory
                          :allowed-actions #{:cancel}}
                         "inventory-command-manual")))
    (doseq [[stream-id close-type]
            [[:inventory-stream-close :close]
             [:inventory-stream-second :close]]]
      (submit! {:command/type :stream/open :run/id :inventory-work-run
                :stream {:stream/id stream-id :lease-ids #{} :root-ids #{}}}
               (str "inventory-stream:" stream-id))
      (when (= :close close-type)
        (submit! {:command/type :stream/close :stream/id stream-id
                  :reason :inventory}
                 (str "inventory-stream-close:" stream-id))))

    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :inventory-main :fence])
          grant {:grant/id :inventory-grant :generation/id :inventory-main
                 :activation/id :inventory-main-activation :domain :production
                 :operations #{:mock/create :mock/do :mock/compensate}
                 :fence fence}
          intent (fn [id operation-id operation key]
                   {:intent/id id :operation/id operation-id
                    :generation/id :inventory-main
                    :activation/id :inventory-main-activation
                    :grant/id :inventory-grant :domain :production
                    :adapter :mock :operation operation
                    :idempotency-key key :payload {:key key}
                    :recovery-policy :retain :fence fence})]
      (submit! {:command/type :grant/register :grant grant} "inventory-grant")
      (let [acquire-intent (assoc
                            (intent :inventory-acquire-intent
                                    :inventory-acquire-operation
                                    :mock/create "inventory-acquire")
                            :recovery-policy :required)]
        (submit! {:command/type :intent/create :intent acquire-intent}
                 "inventory-intent-create")
        (submit! {:command/type :intent/dispatch
                  :intent/id :inventory-acquire-intent}
                 "inventory-intent-dispatch")
        (let [durable-intent (get-in (coordinator/read-kernel-state runtime)
                                     [:intents :inventory-acquire-intent])
              release-token
              {:recovery/id (canonical/content-id
                             :recovery (assoc durable-intent :status :pending))
               :adapter :mock :catalog/id (:catalog/id catalog)
               :catalog-runtime/id
               (get-in build [:catalog-runtime :catalog-runtime/id])
               :handler :inventory/recover :handler/version 1
               :fence fence :payload {:id :physical}}
              acquire-receipt
              (receipt :inventory-acquire-intent
                       :inventory-acquire-operation :succeeded
                       {:external-ref {:mock/id :physical}
                        :recovery-token release-token})]
          (record-test-receipt!
           runtime acquire-receipt "inventory-receipt")
          (submit! {:command/type :command/issue
                    :run/id :inventory-work-run
                    :command {:command/id :inventory-command-delivery
                              :command/type :inventory/delivery
                              :intent/id :inventory-acquire-intent
                              :lease-ids #{} :root-ids #{}}}
                   "inventory-command-delivery")
          (submit! {:command/type :command/complete
                    :command/id :inventory-command-delivery
                    :result :inventory-result}
                   "inventory-command-delivery-complete")
          (submit! {:command/type :lease/acquire-from-receipt
                    :receipt/id (:receipt/id acquire-receipt)
                    :lease {:lease/id :inventory-physical
                            :lease/type :physical}}
                   "inventory-lease-from-receipt")
          (let [release-intent
                {:intent/id :inventory-release-intent
                 :operation/id :inventory-release-operation
                 :idempotency-key "inventory-release"
                 :payload {:recovery-token release-token}
                 :recovery-policy :retain}]
            (maintenance-release-plan!
             runtime {:command/type :lease/plan-release
                      :lease/id :inventory-physical :intent release-intent}
             "inventory-release-plan")
            (record-test-receipt!
             runtime (receipt :inventory-release-intent
                              :inventory-release-operation :succeeded {})
             "inventory-release-receipt"))))
      (let [manual-intent (intent :inventory-manual-intent
                                  :inventory-manual-operation
                                  :mock/do "inventory-manual")]
        (submit! {:command/type :intent/create :intent manual-intent}
                 "inventory-manual-create")
        (submit! {:command/type :intent/manual
                  :intent/id :inventory-manual-intent :reason :inventory
                  :allowed-actions #{:query}}
                 "inventory-intent-manual"))

      (let [item {:outbox/id :inventory-outbox
                  :run/id :inventory-work-run :type :mock/do
                  :payload {:value 1} :idempotency-key "inventory-outbox"}
            commit-intent (intent :inventory-outbox-intent
                                  :inventory-outbox-operation
                                  :mock/do "inventory-outbox")]
        (submit! {:command/type :outbox/stage :outbox item}
                 "inventory-outbox-stage")
        (submit! {:command/type :outbox/begin-commit
                  :outbox/id :inventory-outbox :intent commit-intent}
                 "inventory-outbox-begin")
        (submit! {:command/type :intent/dispatch
                  :intent/id :inventory-outbox-intent}
                 "inventory-outbox-dispatch")
        (let [commit-receipt (receipt :inventory-outbox-intent
                                      :inventory-outbox-operation :succeeded {})]
          (record-test-receipt!
           runtime commit-receipt "inventory-outbox-receipt")
          (submit! {:command/type :outbox/record-result
                    :outbox/id :inventory-outbox :status :committed
                    :receipt/id (:receipt/id commit-receipt)}
                   "inventory-outbox-result"))
        (submit! {:command/type :outbox/compensate
                  :outbox/id :inventory-outbox :attempt 1
                  :compensation {:type :mock/compensate}}
                 "inventory-compensate")
        (let [compensation-intent
              (intent :inventory-compensation-intent
                      :inventory-compensation-operation
                      :mock/compensate "inventory-compensation")]
          (submit! {:command/type :outbox/begin-compensation
                    :outbox/id :inventory-outbox :intent compensation-intent}
                   "inventory-compensation-begin")
          (submit! {:command/type :intent/dispatch
                    :intent/id :inventory-compensation-intent}
                   "inventory-compensation-dispatch")
          (let [compensation-receipt
                (receipt :inventory-compensation-intent
                         :inventory-compensation-operation :succeeded {})]
            (record-test-receipt!
             runtime compensation-receipt "inventory-compensation-receipt")
            (submit! {:command/type :outbox/compensation-result
                      :outbox/id :inventory-outbox :status :compensated
                      :receipt/id (:receipt/id compensation-receipt)}
                     "inventory-compensation-result"))))
      (stage! :inventory-candidate :inventory-candidate-activation #{}
              "inventory-candidate-stage")
      (submit! {:command/type :run/begin :run/id :inventory-candidate-run
                :generation/id :inventory-candidate :domain :candidate}
               "inventory-candidate-run")
      (submit! {:command/type :outbox/stage
                :outbox {:outbox/id :inventory-candidate-outbox
                         :run/id :inventory-candidate-run :type :mock/do
                         :payload {} :idempotency-key "candidate"}}
               "inventory-candidate-outbox")
      (submit! {:command/type :outbox/discard
                :outbox/id :inventory-candidate-outbox :reason :candidate}
               "inventory-candidate-discard")
      (submit! {:command/type :run/complete :run/id :inventory-candidate-run}
               "inventory-candidate-complete"))

    (submit! {:command/type :transition/plan
              :transition {:transition/id :inventory-recovery-transition}}
             "inventory-recovery-transition")
    (let [dispatch (trusted-dispatcher runtime {} {})
          plan {:recovery/id :inventory-recovery
                :generation/id :inventory-candidate
                :activation/id :inventory-candidate-activation
                :lease-ids #{} :recovery/graph {}}]
      (submit-recovery-admission!
       dispatch {:command/type :transition/change-status
                 :transition/id :inventory-recovery-transition
                 :status :aborting
                 :candidate-generation :inventory-candidate
                 :recovery plan :failure :inventory}
       "inventory-recovery-plan")
      (recovery/execute-recovery! runtime dispatch plan {}))

    (submit! {:command/type :process/register
              :process {:process/id :inventory-process
                        :generation/id :inventory-main
                        :activation/id :inventory-main-activation
                        :lease-ids #{} :root-ids #{}}}
             "inventory-process-register")
    (doseq [[status key] [[:starting "starting"] [:running "running"]]]
      (submit! {:command/type :process/change-status
                :process/id :inventory-process :status status}
               (str "inventory-process-" key)))
    (doseq [[task-id terminal]
            [[:inventory-task-complete :complete]
             [:inventory-task-cancel :cancel]]]
      (submit! {:command/type :process/task-begin
                :process/id :inventory-process :task/id task-id}
               (str "inventory-task-begin:" task-id))
      (submit! {:command/type (if (= :complete terminal)
                               :process/task-complete :process/task-cancel)
                :process/id :inventory-process :task/id task-id
                :result :ok :reason :inventory}
               (str "inventory-task-end:" task-id)))
    (doseq [[status key] [[:draining "draining"] [:stopping "stopping"]
                          [:stopped "stopped"]]]
      (submit! {:command/type :process/change-status
                :process/id :inventory-process :status status}
               (str "inventory-process-" key)))

    (stage! :inventory-provider-generation :inventory-provider-activation
            #{:inventory-provider} "inventory-provider-generation")
    (submit! {:command/type :generation/ready
              :generation/id :inventory-provider-generation}
             "inventory-provider-generation-ready")
    (let [route (provider/broker-root
                 {:inventory-provider {:lease/id :inventory-provider}})]
      (submit! {:command/type :broker/publish-route :broker/id :inventory-broker
                :expected-revision/id nil
                :route {:root/id (:root/id route)
                        :generation/id :inventory-provider-generation
                        :activation/id :inventory-provider-activation
                        :lease-ids #{:inventory-provider}
                        :routes (:root/content route)}}
               "inventory-route")
      (submit! {:command/type :broker/request-begin
                :broker/id :inventory-broker :request/id :inventory-request
                :lease/id :inventory-provider}
               "inventory-request")
      (submit! {:command/type :broker/request-complete
                :request/id :inventory-request :result :ok}
               "inventory-request-complete")
      (submit! {:command/type :broker/delete-route
                :broker/id :inventory-broker
                :expected-revision/id
                (get-in (coordinator/read-kernel-state runtime)
                        [:broker-revision-heads :inventory-broker])
                :reason :inventory}
               "inventory-route-delete"))

    (stage! :inventory-failed-generation :inventory-failed-activation #{}
            "inventory-failed-stage")
    (submit! {:command/type :generation/fail
              :generation/id :inventory-failed-generation :reason :inventory}
             "inventory-generation-fail")
    (submit! {:command/type :generation/release
              :generation/id :inventory-failed-generation
              :release/provenance {:source :external
                                   :admission/id
                                   "inventory-generation-release-failed"}}
             "inventory-generation-release-failed")
    (stage! :inventory-release-generation :inventory-release-activation
            #{:inventory-generation-physical}
            "inventory-release-generation-stage")
    (submit! {:command/type :generation/fail
              :generation/id :inventory-release-generation
              :reason :inventory}
             "inventory-release-generation-fail")
    (let [state (coordinator/read-kernel-state runtime)
          lease (get-in state [:leases :inventory-generation-physical])
          token (:recovery-token lease)
          release-intent (lifecycle/release-intent lease token 1)]
      (submit! {:command/type :generation/release
                :generation/id :inventory-release-generation
                :release/provenance {:source :external
                                     :admission/id
                                     "inventory-release-generation-plan"}
                :release-intents
                {:inventory-generation-physical release-intent}}
               "inventory-release-generation-plan")
      (record-test-receipt!
       runtime (receipt (:intent/id release-intent)
                        (:operation/id release-intent)
                        :failed {:error {:reason :inventory}})
       "inventory-release-generation-receipt")
      (submit! {:command/type :generation/release-resolve
                :generation/id :inventory-release-generation
                :action :retry :operator/id :inventory/operator
                :evidence {:ticket :inventory/retry}
                :release-intents
                {:inventory-generation-physical
                 {:intent/id :inventory-release-retry-intent}}}
               "inventory-release-generation-resolve")
      (let [retry-operation-id
            (get-in (coordinator/read-kernel-state runtime)
                    [:intents :inventory-release-retry-intent :operation/id])]
        (record-test-receipt!
         runtime (receipt :inventory-release-retry-intent
                          retry-operation-id :succeeded {})
         "inventory-release-generation-retry-receipt"))
      (submit! {:command/type :generation/release-finalize
                :generation/id :inventory-release-generation}
               "inventory-release-generation-finalize"))
    (stage! :inventory-drained-generation :inventory-drained-activation #{}
            "inventory-drained-stage")
    (submit! {:command/type :generation/ready
              :generation/id :inventory-drained-generation}
             "inventory-drained-ready")
    (submit! {:command/type :generation/drain
              :generation/id :inventory-drained-generation
              :reason :inventory}
             "inventory-generation-drain")
    (submit! {:command/type :generation/retain
              :generation/id :inventory-drained-generation}
             "inventory-generation-retain")
    (submit! {:command/type :generation/release
              :generation/id :inventory-drained-generation
              :release/provenance {:source :external
                                   :admission/id
                                   "inventory-generation-release-retained"}}
             "inventory-generation-release-retained")
    (stage! :inventory-revoked-generation :inventory-revoked-activation #{}
            "inventory-revoked-stage")
    (submit! {:command/type :generation/revoke
              :generation/id :inventory-revoked-generation
              :reason :inventory}
             "inventory-generation-revoke")
    (submit! {:command/type :generation/release
              :generation/id :inventory-revoked-generation
              :release/provenance {:source :external
                                   :admission/id
                                   "inventory-generation-release-revoked"}}
             "inventory-generation-release-revoked")

    (submit! {:command/type :run/begin :run/id :inventory-timeout-run
              :deadline 10 :timeout-policy :cancel}
             "inventory-timeout-run")
    (submit! {:command/type :progress/timeout :kind :run
              :id :inventory-timeout-run :now 10}
             "inventory-progress-timeout")
    (submit! {:command/type :run/complete :run/id :inventory-work-run
              :result :done}
             "inventory-work-complete")
    {:seen @seen :state (coordinator/read-kernel-state runtime)}))

(deftest v03-every-public-command-has-a-legal-admitted-case
  (let [{:keys [seen state]} (exercise-legal-command-inventory!)
        module-commands #{:module/install :module/command
                          :module/upgrade :module/retire}]
    ;; Module-bearing legal cases require an installed runtime Context and are
    ;; exercised as one full loop in module-seam-test.
    (is (= (set/difference kernel/command-types module-commands) seen)
        (pr-str {:missing (set/difference kernel/command-types
                                          module-commands seen)
                 :unexpected (set/difference seen kernel/command-types)}))
    (is (kernel/valid-state? state))))

(deftest v03-every-public-command-rejects-non-edn-before-append
  (let [{:keys [runtime journal]} (fixture-runtime)]
    (doseq [command-type kernel/command-types]
      (let [before (coordinator/read-kernel-state runtime)
            offset (journal/last-offset journal)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (coordinator/submit-command!
                      runtime {:command/type command-type
                               :raw-handle (Object.)}
                      (str "invalid-command:" command-type))))
        (is (= offset (journal/last-offset journal)) command-type)
        (is (= before (coordinator/read-kernel-state runtime)) command-type)))))

(defspec every-public-command-type-is-routed-through-decide 200
  (prop/for-all [command-type (gen/elements (vec kernel/command-types))]
    (try
      (kernel/decide (kernel/initial-state) {:command/type command-type})
      true
      (catch clojure.lang.ExceptionInfo error
        (not= :kernel/unknown-command (:error/type (ex-data error))))
      (catch Throwable _ false))))

(def state-machine-operations
  [:begin-run :complete-run :cancel-run
   :issue-command :complete-command :cancel-command
   :open-stream :close-stream
   :invalid-missing-run :invalid-cross-lease :invalid-retain-active
   :duplicate-request :restart])

(defn- first-id-with-status [records statuses]
  (first (sort-by pr-str
                  (for [[id record] records
                        :when (contains? statuses (:status record))]
                    id))))

(defn- generated-command [state operation step]
  (let [running-run (first-id-with-status (:runs state) #{:running})
        pending-command (first-id-with-status (:commands state)
                                              #{:pending :dispatched})
        open-stream (first-id-with-status (:streams state) #{:open})]
    (case operation
      :begin-run
      [{:command/type :run/begin :run/id (keyword (str "sm-run-" step))} true]

      :complete-run
      (when running-run
        [{:command/type :run/complete :run/id running-run :result :generated} true])

      :cancel-run
      (when running-run
        [{:command/type :run/cancel :run/id running-run :reason :generated} true])

      :issue-command
      (when running-run
        [{:command/type :command/issue :run/id running-run
          :command {:command/id (keyword (str "sm-command-" step))
                    :command/type :generated/work
                    :lease-ids #{} :root-ids #{}}} true])

      :complete-command
      (when pending-command
        [{:command/type :command/complete :command/id pending-command
          :result :generated} true])

      :cancel-command
      (when pending-command
        [{:command/type :command/cancel :command/id pending-command
          :reason :generated} true])

      :open-stream
      (when running-run
        [{:command/type :stream/open :run/id running-run
          :stream {:stream/id (keyword (str "sm-stream-" step))
                   :lease-ids #{} :root-ids #{}}} true])

      :close-stream
      (when open-stream
        [{:command/type :stream/close :stream/id open-stream
          :reason :generated} true])

      :invalid-missing-run
      [{:command/type :run/complete
        :run/id (keyword (str "sm-missing-run-" step))} false]

      :invalid-cross-lease
      [{:command/type :command/issue
        :run/id (or running-run (keyword (str "sm-missing-parent-" step)))
        :command {:command/id (keyword (str "sm-cross-command-" step))
                  :command/type :generated/invalid
                  :lease-ids #{:lease/not-in-manifest} :root-ids #{}}} false]

      :invalid-retain-active
      [{:command/type :generation/retain
        :generation/id (:active-generation state)} false]

      nil)))

(defn- public-state-machine-holds? [operations]
  (try
    (let [{:keys [runtime journal build]} (fixture-runtime)]
      (stage-and-activate! runtime build :sm-generation :sm-activation)
      (loop [runtime runtime step 0 operations operations history []]
        (if-let [operation (first operations)]
          (let [before (coordinator/read-kernel-state runtime)
                offset (journal/last-offset journal)]
            (cond
              (= :restart operation)
              (let [_ (coordinator/close-coordinator! runtime)
                    restarted (coordinator/trusted-coordinator
                               journal [catalog] bootstrap-secret)]
                (if (and (= before (coordinator/read-kernel-state restarted))
                         (kernel/valid-state? (coordinator/read-kernel-state restarted)))
                  (recur restarted (inc step) (next operations) history)
                  false))

              (= :duplicate-request operation)
              (if-let [{:keys [request-key reply]} (first history)]
                (let [duplicate-reply
                      (coordinator/submit-command!
                       runtime {:command/type :run/begin
                                :run/id (keyword (str "ignored-" step))}
                       request-key)]
                  (if (and (= reply duplicate-reply)
                           (= offset (journal/last-offset journal))
                           (= before (coordinator/read-kernel-state runtime)))
                    (recur runtime (inc step) (next operations) history)
                    false))
                (recur runtime (inc step) (next operations) history))

              :else
              (if-let [[command legal?] (generated-command before operation step)]
                (let [request-key (str "state-machine-" step)
                      outcome
                      (try
                        (let [reply (coordinator/submit-command!
                                     runtime command request-key)
                              after (coordinator/read-kernel-state runtime)]
                          {:ok? (and legal? (kernel/valid-state? after)
                                     (empty? (kernel/invariant-errors after)))
                           :history (conj history {:request-key request-key
                                                   :reply reply})})
                        (catch clojure.lang.ExceptionInfo _
                          {:ok? (and (not legal?)
                                     (= offset (journal/last-offset journal))
                                     (= before
                                        (coordinator/read-kernel-state runtime)))
                           :history history}))]
                  (if (:ok? outcome)
                    (recur runtime (inc step) (next operations)
                           (:history outcome))
                    false))
                (recur runtime (inc step) (next operations) history))))
          true)))
    (catch Throwable _ false)))

(defspec public-command-state-machine-preserves-or-rejects-atomically 100
  (prop/for-all [operations (gen/vector (gen/elements state-machine-operations)
                                        1 80)]
    (public-state-machine-holds? operations)))

(deftest v03-bounded-chaos-cutover-drain-and-release-leaves-no-live-obligations
  (let [{:keys [runtime build]} (fixture-runtime)]
    (loop [iteration 0 previous nil]
      (when (< iteration 20)
        (when previous
          (coordinator/submit-command!
           runtime {:command/type :run/begin
                    :run/id (keyword (str "chaos-run-" iteration))}
           (str "chaos-run-" iteration)))
        (let [generation-id (keyword (str "chaos-g-" iteration))
              activation-id (keyword (str "chaos-a-" iteration))]
          (stage-and-activate! runtime build generation-id activation-id)
          (when previous
            (coordinator/submit-command!
             runtime {:command/type :run/complete
                      :run/id (keyword (str "chaos-run-" iteration))
                      :result {:status :drained}}
             (str "chaos-complete-" iteration))
            (release-generation-continuation!
             runtime nil previous {} (str "chaos-release-" iteration)
             {:source :generation-drain :generation/id previous}))
          (recur (inc iteration) generation-id))))
    (let [state (coordinator/read-kernel-state runtime)]
      (is (kernel/valid-state? state))
      (is (progress/quiescent? state))
      (is (= 1 (count (filter #(not= :released (:generation/status %))
                              (vals (:generations state))))))
      (is (empty? (filter #(= :live (:status %)) (vals (:borrowers state)))))
      (is (empty? (kernel/pending-intent-ids state)))
      (is (= #{(:active-generation state)}
             (set (mapcat :owner-generations (vals (:leases state)))))))))

(deftest v03-reproducible-soak-report-bounds-live-resource-growth
  (let [first-report (validation/run-cutover-soak! 25)
        second-report (validation/run-cutover-soak! 25)]
    (is (= (:validation/report-id first-report)
           (:validation/report-id second-report)))
    (is (:valid-state? first-report))
    (is (:quiescent? first-report))
    (is (<= (get-in first-report [:max-live :generations]) 2))
    (is (<= (get-in first-report [:max-live :borrowers]) 1))
    (is (<= (get-in first-report [:max-live :roots]) 2))
    (is (<= (get-in first-report [:max-live :blobs]) 2))
    (is (= 1 (get-in first-report [:final-live :roots])))
    (is (= 1 (get-in first-report [:final-live :blobs])))
    (is (zero? (get-in first-report [:final-live :pending-intents])))
    (is (pos? (get-in first-report [:performance :ms-per-iteration])))))

(deftest v03-chaos-report-covers-failure-rollback-timeout-and-restart
  (let [first-report (validation/run-equivalent-effects-chaos! 20 {:seed 3})
        second-report (validation/run-equivalent-effects-chaos! 20 {:seed 3})]
    (is (= (:validation/report-id first-report)
           (:validation/report-id second-report)))
    (doseq [counter [:candidate-failures :cutovers :rollbacks
                     :logical-timeouts :coordinator-restarts
                     :worker-crashes :provider-failures]]
      (is (pos? (get-in first-report [:counters counter])) counter))
    (is (:valid-state? first-report))
    (is (:quiescent? first-report))
    (is (= 1 (:final-non-released-generations first-report)))
    (is (zero? (:manual-count first-report)))
    (is (<= (get-in first-report [:max-live :generations]) 2))
    (is (<= (get-in first-report [:max-live :roots]) 2))
    (is (<= (get-in first-report [:max-live :blobs]) 2))
    (is (zero? (get-in first-report [:final-live :processes])))
    (is (zero? (get-in first-report [:final-live :outbox])))
    (is (zero? (get-in first-report [:final-live :borrowers])))))

(defn- assert-journal-effect-fold! [runtime]
  (let [state (coordinator/read-kernel-state runtime)
        events (vec (mapcat :events
                            (journal/read-batches (:journal runtime) 0 nil)))]
    (is (= (equivalence/kernel-effect-observable state)
           (equivalence/journal-effect-observable events)))
    state))

(deftest non-dispatcher-cannot-record-trusted-boundary-receipt
  (let [{:keys [runtime build]} (fixture-runtime)
        _ (acquire-physical-lease!
           runtime build {:lease/id :capability-lease
                          :external-ref {:mock/id :still-present}})
        _ (lifecycle/stage-generation!
           runtime {:generation/id :capability-generation
                    :build/id (:build/id build)
                    :activation-ids #{:capability-activation}
                    :lease-ids #{:capability-lease}}
           [{:activation/id :capability-activation
             :generation/id :capability-generation}]
           "capability-stage")
        _ (coordinator/submit-command!
           runtime {:command/type :generation/fail
                    :generation/id :capability-generation :reason :test}
           "capability-fail")
        lease (get-in (coordinator/read-kernel-state runtime)
                      [:leases :capability-lease])
        intent (lifecycle/release-intent lease (:recovery-token lease) 1)
        _ (coordinator/submit-command!
           runtime {:command/type :generation/release
                    :generation/id :capability-generation
                    :release/provenance {:source :external
                                         :admission/id "capability-release"}
                    :release-intents {:capability-lease intent}}
           "capability-release")
        receipt (canonical/with-content-id
                 :receipt :receipt/id
                 {:intent/id (:intent/id intent)
                  :operation/id (:operation/id intent)
                  :status :succeeded})
        external-present? (atom true)
        malicious-invocations (atom 0)
        malicious-adapter
        (reify adapter/BoundaryAdapter
          (execute! [_ _] (throw (ex-info "unexpected execute" {})))
          (reconcile! [_ _] nil)
          (recover! [_ _]
            ;; Lie about success without removing the physical object.  A
            ;; public, untrusted factory must be rejected before this runs.
            (swap! malicious-invocations inc)
            {:status :recovered})
          (inspect! [_ _] @external-present?))
        before (coordinator/read-kernel-state runtime)
        offset (journal/last-offset (:journal runtime))
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :receipt/record :receipt receipt}
                 "forged-boundary-receipt")
                nil
                (catch clojure.lang.ExceptionInfo e e))
        public-api (set (keys (ns-publics 'ca.jhuo.cordure.coordinator)))
        dispatch (trusted-dispatcher runtime {} {})
        untrusted (dispatcher/dispatcher runtime {:mock malicious-adapter} {})
        factory-error (try
                        (dispatcher/dispatch-intent!
                         untrusted (:intent/id intent))
                        nil
                        (catch clojure.lang.ExceptionInfo e e))]
    (is (= :receipt/trusted-ingress-required
           (:error/type (ex-data error))))
    (is (= offset (journal/last-offset (:journal runtime))))
    (is (= before (coordinator/read-kernel-state runtime)))
    (is @external-present?)
    (is (zero? @malicious-invocations))
    (is (= :dispatcher/capability-missing
           (:error/type (ex-data factory-error))))
    (is (= :release-planned
           (get-in (coordinator/read-kernel-state runtime)
                   [:generations :capability-generation :generation/status])))
    (is (empty? (set/intersection
                 public-api
                 #{'record-boundary-receipt!
                   'record-release-dispatch-failure!
                   'plan-maintenance-lease-release!})))
    (is (nil? (:boundary-capability dispatch)))
    (is (nil? (:capability dispatch)))
    (dispatcher/close-dispatcher! dispatch)))

(deftest dispatcher-capabilities-are-revoked-bounded-and-runtime-scoped
  (let [log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        before [(dispatcher-authority-count) (dispatcher-capability-count)]
        instances (vec (repeatedly 100
                                   #(trusted-dispatcher runtime {} {})))]
    (is (= (mapv #(+ % 100) before)
           [(dispatcher-authority-count) (dispatcher-capability-count)]))
    (doseq [instance instances]
      (dispatcher/close-dispatcher! instance)
      (dispatcher/close-dispatcher! instance))
    (is (= before
           [(dispatcher-authority-count) (dispatcher-capability-count)]))
    (let [stale (trusted-dispatcher runtime {} {})
          restarted (coordinator/trusted-coordinator log [catalog]
                                                     bootstrap-secret)
          error (try
                  (dispatcher/dispatch-intent! stale :does-not-matter)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :dispatcher/capability-missing
             (:error/type (ex-data error))))
      (is (false? @(:runtime/active? runtime)))
      (is (true? @(:runtime/active? restarted)))
      (is (= before
             [(dispatcher-authority-count)
              (dispatcher-capability-count)])))))

(deftest generation-terminal-events-have-an-independent-authority-fold
  (doseq [terminal [:fail :revoke]]
    (let [{:keys [runtime build]} (fixture-runtime)
          generation-id (keyword (str "oracle-terminal-" (name terminal)))
          activation-id (keyword (str "oracle-terminal-a-" (name terminal)))
          grant-id (keyword (str "oracle-terminal-grant-" (name terminal)))
          pending-id (keyword (str "oracle-terminal-pending-" (name terminal)))
          dispatched-id
          (keyword (str "oracle-terminal-dispatched-" (name terminal)))]
      (lifecycle/stage-generation!
       runtime {:generation/id generation-id :build/id (:build/id build)
                :activation-ids #{activation-id} :lease-ids #{}}
       [{:activation/id activation-id :generation/id generation-id}]
       (str "oracle-terminal-stage:" terminal))
      (let [fence (get-in (coordinator/read-kernel-state runtime)
                          [:generations generation-id :fence])]
        (coordinator/submit-command!
         runtime {:command/type :grant/register
                  :grant {:grant/id grant-id :generation/id generation-id
                          :activation/id activation-id :domain :candidate
                          :operations #{:test/effect} :fence fence}}
         (str "oracle-terminal-grant:" terminal))
        (doseq [intent-id [pending-id dispatched-id]]
          (coordinator/submit-command!
           runtime {:command/type :intent/create
                    :intent {:intent/id intent-id
                             :operation/id [terminal intent-id]
                             :generation/id generation-id
                             :activation/id activation-id :grant/id grant-id
                             :domain :candidate :adapter :mock
                             :operation :test/effect :lease-ids #{}
                             :root-ids #{} :fence fence}}
           (str "oracle-terminal-intent:" intent-id)))
        (coordinator/submit-command!
         runtime {:command/type :intent/dispatch :intent/id dispatched-id}
         (str "oracle-terminal-dispatch:" terminal)))
      (coordinator/submit-command!
       runtime {:command/type (if (= terminal :fail)
                                :generation/fail :generation/revoke)
                :generation/id generation-id :reason :test}
       (str "oracle-terminal:" terminal))
      (let [state (assert-journal-effect-fold! runtime)
            actual (equivalence/kernel-effect-observable state)
            mutations [(assoc-in actual [:authority :grants grant-id :status]
                                 :active)
                       (assoc-in actual [:intents pending-id :status] :pending)
                       (assoc-in actual [:intents dispatched-id :status]
                                 :dispatched)
                       (assoc-in actual [:authority :intent-borrowers
                                         [:intent pending-id] :status]
                                 :live)]]
        (is (= :revoked (get-in state [:grants grant-id :status])))
        (is (= :cancelled (get-in state [:intents pending-id :status])))
        (is (= :manual-reconciliation
               (get-in state [:intents dispatched-id :status])))
        (is (= :released
               (get-in state [:borrowers [:intent pending-id] :status])))
        (is (every? #(not= actual %) mutations))))))

(deftest unregistered-self-consistent-catalog-is-rejected-before-append
  (let [semantic (-> catalog
                     (dissoc :catalog/id)
                     (assoc :symbols
                            {'injected/run
                             {:symbol 'injected/run
                              :runtime/key
                              'ca.jhuo.cordure-test/catalog-runtime-increment
                              :version 1}}))
        injected (assoc semantic :catalog/id
                        (canonical/content-id :catalog semantic))
        source (assoc-in program-form [:definitions :consumer :handler]
                         '(fn [n] (injected/run n)))
        normalized (program/normalize-program injected source)
        build (program/build-artifact
               injected (program/validate-ir injected normalized) :sci)
        log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        before (coordinator/read-kernel-state runtime)
        offset (journal/last-offset log)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :program/register :program normalized}
                 "untrusted-self-consistent-program")
                nil
                (catch clojure.lang.ExceptionInfo e e))]
    (is (canonical/content-id? :build (:build/id build)))
    (is (= :catalog/untrusted (:error/type (ex-data error))))
    (is (= offset (journal/last-offset log)))
    (is (= before (coordinator/read-kernel-state runtime)))
    (is (= :catalog/trust-ingress-required
           (:error/type
            (ex-data
             (try
               (coordinator/submit-command!
                runtime {:command/type :catalog/trust :catalog injected}
                "ambient-catalog-trust")
               (catch clojure.lang.ExceptionInfo e e))))))
    (is (= :bootstrap/authority-required
           (:error/type
            (ex-data
             (try
               (supervisor/start-runtime!
                {:journal (journal/memory-journal)
                 :adapters {} :policies {}})
               (catch clojure.lang.ExceptionInfo e e))))))
    (let [unconfigured (coordinator/coordinator (journal/memory-journal))
          unconfigured-error
          (try
            (coordinator/submit-command!
             unconfigured {:command/type :program/register :program normalized}
             "unconfigured-program")
            nil
            (catch clojure.lang.ExceptionInfo e e))]
      (is (= :catalog/untrusted
             (:error/type (ex-data unconfigured-error))))
      (is (zero? (journal/last-offset (:journal unconfigured)))))
    (let [restarted (coordinator/coordinator log)]
      (is (= catalog
             (get-in (coordinator/read-kernel-state restarted)
                     [:trusted-catalogs (:catalog/id catalog)])))
      (is (nil? (get-in (coordinator/read-kernel-state restarted)
                        [:trusted-catalogs (:catalog/id injected)]))))))

(deftest catalog-bootstrap-is-authenticated-and-restart-reconciles-exact-root
  (let [catalog-b-semantic (assoc (dissoc catalog :catalog/id)
                                  :catalog/revision :restart-extra)
        catalog-b (assoc catalog-b-semantic :catalog/id
                         (canonical/content-id :catalog catalog-b-semantic))
        log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator
                 log [catalog catalog-b] bootstrap-secret)
        offset (journal/last-offset log)
        public-api (set (keys (ns-publics 'ca.jhuo.cordure)))]
    (is (not (contains? public-api 'trusted-coordinator)))
    (doseq [[catalogs secret]
            [[[catalog] bootstrap-secret]
             [[catalog catalog-b]
              "wrong-bootstrap-authority-that-is-long-enough"]]]
      (let [error (try
                    (coordinator/trusted-coordinator log catalogs secret)
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :catalog/trust-root-reconciliation
               (:error/type (ex-data error))))
        (is (= offset (journal/last-offset log)))))
    (is (= #{(:catalog/id catalog) (:catalog/id catalog-b)}
           (set (keys (:trusted-catalogs
                       (coordinator/read-kernel-state runtime))))))))

(deftest journal-oracle-folds-command-intent-outbox-and-recovery-timeout
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :timeout-generation :timeout-activation)
    (coordinator/submit-command!
     runtime {:command/type :run/begin :run/id :timeout-parent
              :deadline 20 :timeout-policy :cancel}
     "timeout-parent")
    (coordinator/submit-command!
     runtime {:command/type :command/issue :run/id :timeout-parent
              :command {:command/id :timeout-command
                        :command/type :timeout/work
                        :lease-ids #{} :root-ids #{}
                        :deadline 10
                        :timeout-policy :manual-reconciliation}}
     "timeout-command")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :timeout-generation :fence])]
      (coordinator/submit-command!
       runtime {:command/type :grant/register
                :grant {:grant/id :timeout-grant
                        :generation/id :timeout-generation
                        :activation/id :timeout-activation
                        :domain :production :operations #{:timeout/work}
                        :fence fence}}
       "timeout-grant")
      (coordinator/submit-command!
       runtime {:command/type :intent/create
                :intent {:intent/id [:timeout :intent]
                         :operation/id :timeout-operation
                         :generation/id :timeout-generation
                         :activation/id :timeout-activation
                         :grant/id :timeout-grant :domain :production
                         :adapter :mock :operation :timeout/work
                         :idempotency-key "timeout-intent" :payload {}
                         :recovery-policy :retain :fence fence
                         :deadline 10
                         :timeout-policy :manual-reconciliation}}
       "timeout-intent"))
    (coordinator/submit-command!
     runtime {:command/type :outbox/stage
              :outbox {:outbox/id "timeout-outbox"
                       :run/id :timeout-parent :type :timeout/work
                       :payload {} :idempotency-key "timeout-outbox"
                       :deadline 10
                       :timeout-policy :manual-reconciliation}}
     "timeout-outbox")
    (doseq [[kind id] [[:command :timeout-command]
                       [:intent [:timeout :intent]]
                       [:outbox "timeout-outbox"]]]
      (coordinator/submit-command!
       runtime {:command/type :progress/timeout :kind kind :id id :now 10}
       (str "timeout:" (pr-str kind) ":" (pr-str id))))
    (coordinator/submit-command!
     runtime {:command/type :progress/timeout :kind :run
              :id :timeout-parent :now 20}
     "timeout:parent")
    (let [state (assert-journal-effect-fold! runtime)]
      (is (kernel/valid-state? state))
      (is (progress/quiescent? state)))))

(deftest journal-oracle-folds-release-and-generation-release-timeout
  (testing "ownerless physical release"
    (let [{:keys [runtime build]} (fixture-runtime)
          _ (acquire-physical-lease!
             runtime build {:lease/id :timeout-maintenance-lease
                            :external-ref {:mock/id :maintenance}})
          lease (get-in (coordinator/read-kernel-state runtime)
                        [:leases :timeout-maintenance-lease])
          intent-dispatcher (trusted-dispatcher runtime {} {})]
      ;; Use the real Lifecycle composition, then simulate the supported crash
      ;; point after durable planning and before Dispatcher effect invocation.
      (is (= :test/stop-after-plan
             (:error/type
              (ex-data
               (try
                 (binding [checkpoint/*checkpoint-hook*
                           (fn [point _]
                             (when (= :lease/release-planned point)
                               (throw (ex-info "stop after durable plan"
                                               {:error/type
                                                :test/stop-after-plan}))))]
                   (lifecycle/release-lease!
                    runtime intent-dispatcher :timeout-maintenance-lease
                    (:recovery-token lease) nil 10
                    "timeout-maintenance"))
                 (catch clojure.lang.ExceptionInfo e e))))))
      (coordinator/submit-command!
       runtime {:command/type :progress/timeout :kind :release
                :id :timeout-maintenance-lease :now 10}
      "timeout-maintenance")
      (let [state (assert-journal-effect-fold! runtime)]
        (is (kernel/valid-state? state))
        (is (progress/quiescent? state)))))
  (testing "Generation release workflow and its physical child"
    (let [{:keys [runtime build]} (fixture-runtime)
          _ (acquire-physical-lease!
             runtime build {:lease/id :timeout-generation-lease
                            :external-ref {:mock/id :generation}})
          _ (lifecycle/stage-generation!
             runtime {:generation/id :timeout-release-generation
                      :build/id (:build/id build)
                      :activation-ids #{:timeout-release-activation}
                      :lease-ids #{:timeout-generation-lease}}
             [{:activation/id :timeout-release-activation
               :generation/id :timeout-release-generation}]
             "timeout-release-stage")
          _ (coordinator/submit-command!
             runtime {:command/type :generation/fail
                      :generation/id :timeout-release-generation
                      :reason :test}
             "timeout-release-fail")
          lease (get-in (coordinator/read-kernel-state runtime)
                        [:leases :timeout-generation-lease])
          intent (assoc (lifecycle/release-intent
                         lease (:recovery-token lease) 1)
                        :deadline 10)]
      (coordinator/submit-command!
       runtime {:command/type :generation/release
                :generation/id :timeout-release-generation
                :release/provenance {:source :external
                                     :admission/id
                                     "timeout-generation-release"}
                :deadline 10
                :release-intents {:timeout-generation-lease intent}}
       "timeout-generation-release")
      (coordinator/submit-command!
       runtime {:command/type :progress/timeout :kind :generation-release
                :id :timeout-release-generation :now 10}
       "timeout-generation-workflow")
      (let [state (assert-journal-effect-fold! runtime)]
        (is (kernel/valid-state? state))
        (is (progress/quiescent? state))))))

(deftest kernel-equivalence-is-total-over-heterogeneous-edn-ids
  (let [ids [1 :keyword "string" [:vector 1] {:map :id}]
        records (into {} (map (fn [id] [id {:intent/id id
                                             :status :manual-reconciliation}])
                              ids))
        left (assoc (kernel/initial-state) :intents records)
        middle (assoc (kernel/initial-state) :intents
                      (into (array-map) (reverse (seq records))))
        right (assoc middle :journal/offset 99)]
    (is (equivalence/k-equivalent? left left))
    (is (equivalence/k-equivalent? left middle))
    (is (equivalence/k-equivalent? middle left))
    (is (and (equivalence/k-equivalent? left middle)
             (equivalence/k-equivalent? middle right)
             (equivalence/k-equivalent? left right)))
    (is (= (equivalence/journal-effect-observable
            (mapv (fn [id]
                    {:event/type :intent/created
                     :intent {:intent/id id :status :pending}})
                  ids))
           (equivalence/journal-effect-observable
            (mapv (fn [id]
                    {:event/type :intent/created
                     :intent {:intent/id id :status :pending}})
                  (reverse ids)))))))

(deftest failed-retained-and-revoked-release-are-external-finite-admissions
  (doseq [source-status [:failed :retained :revoked]]
    (testing (name source-status)
      (let [log (journal/memory-journal)
            runtime (:runtime
                     (supervisor/start-runtime!
                      {:journal log :adapters {} :policies {}
                       :bootstrap-secret bootstrap-secret
                       :trusted-catalogs [catalog]}))
            normalized (program/normalize-program catalog program-form)
            build (program/build-artifact
                   catalog (program/validate-ir catalog normalized) :jvm)
            generation-id (keyword (str "classified-" (name source-status)))
            activation-id (keyword (str "classified-a-" (name source-status)))
            lease-id (keyword (str "classified-l-" (name source-status)))]
        (coordinator/submit-command!
         runtime {:command/type :program/register :program normalized}
         (str "classified-program:" source-status))
        (coordinator/submit-command!
         runtime {:command/type :build/register :build build}
         (str "classified-build:" source-status))
        (acquire-physical-lease!
         runtime build {:lease/id lease-id
                        :external-ref {:mock/id lease-id}})
        (lifecycle/stage-generation!
         runtime {:generation/id generation-id :build/id (:build/id build)
                  :activation-ids #{activation-id} :lease-ids #{lease-id}}
         [{:activation/id activation-id :generation/id generation-id}]
         (str "classified-stage:" source-status))
        (case source-status
          :failed
          (coordinator/submit-command!
           runtime {:command/type :generation/fail
                    :generation/id generation-id :reason :test}
           (str "classified-fail:" source-status))
          :retained
          (do
            (coordinator/submit-command!
             runtime {:command/type :generation/drain
                      :generation/id generation-id :reason :test}
             (str "classified-drain:" source-status))
            (coordinator/submit-command!
             runtime {:command/type :generation/retain
                      :generation/id generation-id}
             (str "classified-retain:" source-status)))
          :revoked
          (coordinator/submit-command!
           runtime {:command/type :generation/revoke
                    :generation/id generation-id :reason :test}
           (str "classified-revoke:" source-status)))
        (let [before (coordinator/read-kernel-state runtime)
              lease (get-in before [:leases lease-id])
              intent (assoc (lifecycle/release-intent
                             lease (:recovery-token lease) 1)
                            :deadline 10)
              command {:command/type :generation/release
                       :generation/id generation-id :deadline 10
                       :release/provenance {:source :external
                                            :admission/id
                                            (str "classified-release:"
                                                 source-status)}
                       :release-intents {lease-id intent}}
              prior (progress/ranking-tuple before)
              reply (coordinator/submit-command!
                     runtime command (str "classified-release:" source-status))
              after (coordinator/read-kernel-state runtime)
              next (progress/ranking-tuple after)]
          (is (= :external-finite-admission
                 (progress/generation-release-classification before command)))
          (is (= :release-planned (:status reply)))
          (is (pos? (compare next prior)))
          (is (empty? (progress/progress-errors after)))
          (is (kernel/valid-state? after)))))))

(deftest v03-deployment-evidence-gate-lists-blockers-and-content-addresses-pass
  (is (seq (validation/deployment-evidence-errors {})))
  (let [adapter-evidence
        {:contract/id :target/contract-v1
         :reconciliation/branches validation/required-reconciliation-branches
         :fresh-jvm-crash-matrix/passed? true}
        evidence
        {:coordinator/mode :single
         :journal {:fsync? true :failure-model "fsync + atomic append"}
         :root-store {:durable? true :failure-model "fsync + atomic rename"}
         :catalog/id (:catalog/id catalog)
         :canonicalizer/version 3
         :adapters (zipmap validation/required-adapter-kinds
                           (repeat adapter-evidence))
         :candidate-boundary
         {:launcher/enforced #{:cpu :filesystem :network :process-count}
          :probes (zipmap validation/required-candidate-probes
                          (repeat {:status :passed :evidence "target-log"}))}
         :long-chaos {:iterations 1000 :valid-state? true :quiescent? true
                      :unexplained-leaks 0 :pending-obligations 0}
         :performance {:limit-ms-per-iteration 100
                       :observed-ms-per-iteration 80}}
        report (validation/assert-deployment-evidence! evidence)]
    (is (= [{:evidence/error :canonicalizer-version
             :expected canonical/canonicalizer-version :actual 2}]
           (filterv #(= :canonicalizer-version (:evidence/error %))
                    (validation/deployment-evidence-errors
                     (assoc evidence :canonicalizer/version 2)))))
    (is (empty? (validation/deployment-evidence-errors evidence)))
    (is (canonical/content-id? :validation-report
                               (:validation/report-id report)))
    (is (= report (validation/assert-deployment-evidence! evidence)))))

(deftest stale-coordinator-is-fenced-and-state-offset-drives-journal-cas
  (let [log (journal/memory-journal)
        first-runtime (coordinator/trusted-coordinator log [catalog]
                                                       bootstrap-secret)
        second-runtime (coordinator/trusted-coordinator log [catalog]
                                                        bootstrap-secret)]
    (coordinator/submit-command!
     second-runtime {:command/type :audit/record :record {:source :new-runtime}}
     "s6-new-runtime")
    (let [offset (journal/last-offset log)
          stale-state (coordinator/read-kernel-state first-runtime)
          live-state (coordinator/read-kernel-state second-runtime)
          error (try
                  (coordinator/submit-command!
                   first-runtime
                   {:command/type :audit/record :record {:source :stale-runtime}}
                   "s6-stale-runtime")
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :coordinator/stale-runtime (:error/type (ex-data error))))
      (is (= offset (journal/last-offset log)))
      (is (= stale-state (coordinator/read-kernel-state first-runtime)))
      (is (= live-state (coordinator/read-kernel-state second-runtime)))
      (is (= (:kernel/root live-state)
             (:kernel/root (coordinator/restore-state log)))))
    ;; An out-of-band append simulates another writer/process. The active
    ;; runtime must expose its stale decision offset instead of borrowing the
    ;; Journal's current head for a new batch.
    (let [offset (journal/last-offset log)
          event-body {:event/type :audit/recorded
                      :record {:source :out-of-band-writer}}
          external-event (assoc event-body :event/schema 1
                                :event/id
                                (canonical/content-id :event event-body))]
      (journal/append-batch!
       log (test-journal-batch "s6-out-of-band" offset [external-event]
                               {:status :recorded}))
      (let [before (coordinator/read-kernel-state second-runtime)
            error (try
                    (coordinator/submit-command!
                     second-runtime
                     {:command/type :audit/record :record {:source :must-replay}}
                     "s6-must-replay")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :coordinator/state-journal-diverged
               (:error/type (ex-data error))))
        (is (= (:journal/offset before)
               (:state/offset (ex-data error))))
        (is (= (+ 2 offset) (:journal/offset (ex-data error))))
        (is (= before (coordinator/read-kernel-state second-runtime)))))))

(deftest close-coordinator-serializes-with-in-flight-submit
  (let [log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        admitted (promise)
        continue (promise)
        submitted
        (binding [checkpoint/*checkpoint-hook*
                  (fn [point _]
                    (when (= :command/validated point)
                      (deliver admitted true)
                      @continue))]
          (future
            (coordinator/submit-command!
             runtime {:command/type :audit/record :record {:source :in-flight}}
             "s6-in-flight")))]
    (is (= true (deref admitted 5000 ::timeout)))
    (let [closing (future (coordinator/close-coordinator! runtime))]
      (is (= ::timeout (deref closing 50 ::timeout)))
      (deliver continue true)
      (is (= {:status :recorded} (deref submitted 5000 ::timeout)))
      (is (= runtime (deref closing 5000 ::timeout))))
    (let [state (coordinator/read-kernel-state runtime)
          error (try
                  (coordinator/submit-command!
                   runtime {:command/type :audit/record :record {:source :late}}
                   "s6-after-close")
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :coordinator/stale-runtime (:error/type (ex-data error))))
      (is (= (:kernel/root state)
             (:kernel/root (coordinator/restore-state log)))))))

(deftest append-before-state-publication-restarts-from-the-durable-head
  (let [log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        crash
        (try
          (binding [checkpoint/*checkpoint-hook*
                    (fn [point _]
                      (when (= :journal/appended point)
                        (throw (Error. "hard crash before State publication"))))]
            (coordinator/submit-command!
             runtime {:command/type :audit/record
                      :record {:source :append-before-publish}}
             "s6-append-before-publish"))
          nil
          (catch Error error error))
        stale-state (coordinator/read-kernel-state runtime)
        durable-offset (journal/last-offset log)
        restarted (coordinator/trusted-coordinator log [catalog]
                                                 bootstrap-secret)
        replayed (coordinator/restore-state log)]
    (is (instance? Error crash))
    (is (< (:journal/offset stale-state) durable-offset))
    (is (= replayed (coordinator/read-kernel-state restarted)))
    (is (= :append-before-publish
           (-> (coordinator/read-kernel-state restarted) :audit last :source)))
    (is (= :coordinator/stale-runtime
           (:error/type
            (ex-data
             (try
               (coordinator/submit-command!
                runtime {:command/type :audit/record :record {:source :stale}}
                "s6-append-stale")
               (catch clojure.lang.ExceptionInfo error error))))))
    (is (= {:status :recorded}
           (coordinator/submit-command!
            restarted {:command/type :audit/record :record {:source :continued}}
            "s6-append-continued")))
    (is (= (:kernel/root (coordinator/read-kernel-state restarted))
           (:kernel/root (coordinator/restore-state log))))))

(defn- prepare-dispatched-effect-intent! [runtime build]
  (stage-and-activate! runtime build :s6-effect-generation :s6-effect-activation)
  (let [fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations :s6-effect-generation :fence])]
    (coordinator/submit-command!
     runtime {:command/type :grant/register
              :grant {:grant/id :s6-effect-grant
                      :generation/id :s6-effect-generation
                      :activation/id :s6-effect-activation
                      :domain :production :fence fence
                      :operations #{:s6/effect}}}
     "s6-effect-grant")
    (coordinator/submit-command!
     runtime {:command/type :intent/create
              :intent {:intent/id :s6-effect-intent
                       :operation/id :s6-effect-operation
                       :generation/id :s6-effect-generation
                       :activation/id :s6-effect-activation
                       :grant/id :s6-effect-grant :domain :production
                       :adapter :s6 :operation :s6/effect
                       :idempotency-key "s6-effect" :payload {}
                       :recovery-policy :retain :fence fence}}
     "s6-effect-intent")
    (coordinator/submit-command!
     runtime {:command/type :intent/dispatch :intent/id :s6-effect-intent}
     "s6-effect-dispatched")))

(deftest every-dispatcher-effect-entrypoint-checks-authority-before-adapter
  (let [{:keys [runtime journal build]} (fixture-runtime)
        _ (prepare-dispatched-effect-intent! runtime build)]
    (doseq [reconciliation-status [:not-executed :applied :unknown]]
      (let [calls (atom [])
            boundary
            (reify adapter/BoundaryAdapter
              (execute! [_ _] (swap! calls conj :execute) nil)
              (reconcile! [_ _]
                (swap! calls conj :reconcile)
                {:reconciliation/status reconciliation-status})
              (recover! [_ _] (swap! calls conj :recover) nil)
              (inspect! [_ _] (swap! calls conj :inspect) nil))
            untrusted (dispatcher/dispatcher runtime {:s6 boundary} {})
            error (try
                    (dispatcher/reconcile-intent! untrusted :s6-effect-intent)
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :dispatcher/capability-missing
               (:error/type (ex-data error))))
        (is (empty? @calls))))
    (let [calls (atom [])
          boundary
          (reify adapter/BoundaryAdapter
            (execute! [_ _] (swap! calls conj :execute) nil)
            (reconcile! [_ _] (swap! calls conj :reconcile) nil)
            (recover! [_ _] (swap! calls conj :recover) nil)
            (inspect! [_ _] (swap! calls conj :inspect) nil))
          closed (trusted-dispatcher runtime {:s6 boundary} {})]
      (dispatcher/close-dispatcher! closed)
      (is (= :dispatcher/capability-missing
             (:error/type
              (ex-data
               (try
                 (dispatcher/reconcile-intent! closed :s6-effect-intent)
                 (catch clojure.lang.ExceptionInfo e e))))))
      (is (empty? @calls))
      (let [stale (trusted-dispatcher runtime {:s6 boundary} {})
            _ (coordinator/trusted-coordinator journal [catalog]
                                               bootstrap-secret)
            error (try
                    (dispatcher/reconcile-intent! stale :s6-effect-intent)
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :dispatcher/capability-missing
               (:error/type (ex-data error))))
        (is (empty? @calls))))))

(deftest dispatcher-and-coordinator-close-serialize-with-in-flight-reconcile
  (doseq [close-kind [:dispatcher :coordinator]]
    (testing (name close-kind)
      (let [{:keys [runtime build]} (fixture-runtime)
            _ (prepare-dispatched-effect-intent! runtime build)
            entered (promise)
            continue (promise)
            calls (atom [])
            boundary
            (reify adapter/BoundaryAdapter
              (execute! [_ _] (swap! calls conj :execute) nil)
              (reconcile! [_ intent]
                (swap! calls conj :reconcile)
                (deliver entered true)
                @continue
                (adapter/reconciliation-outcome intent :unknown))
              (recover! [_ _] (swap! calls conj :recover) nil)
              (inspect! [_ _] (swap! calls conj :inspect) nil))
            dispatch (trusted-dispatcher runtime {:s6 boundary} {})
            reconciling (future
                          (dispatcher/reconcile-intent!
                           dispatch :s6-effect-intent))]
        (is (= true (deref entered 5000 ::timeout)))
        (let [closing
              (future
                (case close-kind
                  :dispatcher (dispatcher/close-dispatcher! dispatch)
                  :coordinator (coordinator/close-coordinator! runtime)))]
          (is (= ::timeout (deref closing 50 ::timeout)))
          (deliver continue true)
          (is (= {:status :unknown :intent/id :s6-effect-intent}
                 (deref reconciling 5000 ::timeout)))
          (is (not= ::timeout (deref closing 5000 ::timeout))))
        (is (= [:reconcile] @calls))
        (is (= :dispatcher/capability-missing
               (:error/type
                (ex-data
                 (try
                   (dispatcher/reconcile-intent! dispatch :s6-effect-intent)
                   (catch clojure.lang.ExceptionInfo error error))))))
        (is (= [:reconcile] @calls))
        (coordinator/close-coordinator! runtime)))))

(deftest active-drain-retain-journal-fold-clears-root-observable
  (let [{:keys [runtime journal build]} (fixture-runtime)
        generation-id :s6-root-generation
        activation-id :s6-root-activation]
    (lifecycle/stage-generation!
     runtime {:generation/id generation-id :build/id (:build/id build)
              :activation-ids #{activation-id} :lease-ids #{}
              :entrypoint-root :s6-observable-root}
     [{:activation/id activation-id :generation/id generation-id}]
     "s6-root-stage")
    (lifecycle/cutover! runtime generation-id nil "s6-root-activate")
    (lifecycle/drain-generation! runtime generation-id :test "s6-root-drain")
    (lifecycle/retain-if-drained! runtime generation-id {:reason :test}
                                  "s6-root-retain")
    (let [state (assert-journal-effect-fold! runtime)
          actual (equivalence/kernel-effect-observable state)
          events (vec (mapcat :events (journal/read-batches journal 0 nil)))
          without-drain
          (equivalence/journal-effect-observable
           (remove #(= :generation/draining (:event/type %)) events))]
      (is (nil? (:active-generation state)))
      (is (empty? (:roots actual)))
      (is (not= actual without-drain))
      (is (= {:entrypoint-root :s6-observable-root}
             (:roots without-drain)))
      (is (kernel/valid-state? state))
      (is (progress/quiescent? state)))))

(deftest abort-admission-atomically-persists-recovery-and-survives-crash-prefix
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        acquisition (adapter/execute!
                     boundary {:intent/id :s6-abort-acquire
                               :operation/id :s6-abort-acquire-operation
                               :idempotency-key "s6-abort-physical"
                               :status :pending :adapter :mock
                               :catalog/id (:catalog/id catalog) :fence 0
                               :payload {} :recovery-policy :required})
        _ (acquire-physical-lease!
           runtime build {:lease/id :s6-abort-lease
                          :external-ref (:external-ref acquisition)
                          :recovery-key "s6-abort-physical"})
        dispatch (trusted-dispatcher runtime {:mock boundary} {})
        recovery-plan {:recovery/id :s6-abort-recovery
                       :generation/id :s6-abort-generation
                       :activation/id :s6-abort-activation
                       :lease-ids #{:s6-abort-lease}
                       :recovery/graph {}}]
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :s6-abort-transition}}
     "s6-abort-transition")
    (coordinator/submit-command!
     runtime {:command/type :transition/change-status
              :transition/id :s6-abort-transition :status :applying}
     "s6-abort-applying")
    (lifecycle/stage-generation!
     runtime {:generation/id :s6-abort-generation :build/id (:build/id build)
              :activation-ids #{:s6-abort-activation}
              :lease-ids #{:s6-abort-lease}}
     [{:activation/id :s6-abort-activation
       :generation/id :s6-abort-generation}]
     "s6-abort-stage")
    (let [crash (try
                  (binding [checkpoint/*checkpoint-hook*
                            (fn [point _]
                              (when (= :transition/abort-admitted point)
                                (throw (Error. "hard crash after atomic admission"))))]
                    (lifecycle/abort-candidate!
                     runtime dispatch :s6-abort-transition :s6-abort-generation
                     recovery-plan {} :candidate-rejected "s6-abort"))
                  nil
                  (catch Error error error))
          prefix (coordinator/read-kernel-state runtime)]
      (is (instance? Error crash))
      (is (= :aborting
             (get-in prefix [:transitions :s6-abort-transition :status])))
      (is (= :pending
             (get-in prefix [:recoveries :s6-abort-recovery :status])))
      (is (kernel/valid-state? prefix)))
    (coordinator/close-coordinator! runtime)
    (let [restarted (coordinator/trusted-coordinator journal [catalog]
                                                     bootstrap-secret)
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:mock boundary} :policies {}
                   :bootstrap-secret bootstrap-secret})
          state (coordinator/read-kernel-state restarted)]
      (is (empty? (:errors report)))
      (is (empty? (:manual report)))
      (is (= :completed
             (get-in state [:recoveries :s6-abort-recovery :status])))
      (is (= :aborted
             (get-in state [:transitions :s6-abort-transition :status])))
      (is (= :released
             (get-in state [:generations :s6-abort-generation
                            :generation/status])))
      (is (= :absent (:inspection/status
                      (adapter/inspect! boundary (:external-ref acquisition)))))
      (is (kernel/valid-state? state)))))

(deftest referenced-missing-recovery-event-is-rejected-as-unproducible
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :s6-missing-transition}}
     "s6-missing-transition")
    (lifecycle/stage-generation!
     runtime {:generation/id :s6-missing-generation :build/id (:build/id build)
              :activation-ids #{:s6-missing-activation} :lease-ids #{}}
     [{:activation/id :s6-missing-activation
       :generation/id :s6-missing-generation}]
     "s6-missing-stage")
    (coordinator/close-coordinator! runtime)
    ;; Legacy/corrupt prefix from the pre-S6 schema: Transition references a
    ;; Recovery record that was never appended.
    (let [offset (journal/last-offset journal)
          body {:event/type :transition/status-changed
                :transition/id :s6-missing-transition
                :from :planned :to :aborting
                :candidate-generation :s6-missing-generation
                :recovery/id :s6-never-persisted
                :work/remaining 1}
          event (assoc body :event/schema 1
                       :event/id (canonical/content-id :event body))]
      (journal/append-batch!
       journal (test-journal-batch "s6-legacy-missing-recovery" offset [event]
                                   {:status :aborting})))
    (let [error (try
                  (coordinator/trusted-coordinator journal [catalog]
                                                   bootstrap-secret)
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      (is (= :journal/unproducible-batch
             (:error/type (ex-data error)))))))

(deftest catalog-authority-is-checked-before-runtime-resolution
  (let [log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        attacker-semantic
        (-> catalog
            (dissoc :catalog/id)
            (assoc :symbols
                   {'attacker/run
                    {:symbol 'attacker/run
                     :runtime/key 'missing.attacker.namespace/run
                     :version 1}}))
        attacker (assoc attacker-semantic :catalog/id
                        (canonical/content-id :catalog attacker-semantic))
        calls (atom [])
        attempt (fn [catalogs secret]
                  (with-redefs [catalog-runtime/resolve-runtime-namespaces
                                (fn [artifact]
                                  (swap! calls conj (:catalog/id artifact))
                                  (throw (ex-info "resolver must not run" {})))]
                    (try
                      (coordinator/trusted-coordinator log catalogs secret)
                      nil
                      (catch clojure.lang.ExceptionInfo e e))))
        wrong-secret-error (attempt [attacker]
                                    "wrong-bootstrap-authority-2026-08-17")
        root-error (attempt [attacker] bootstrap-secret)]
    (is (= :catalog/trust-root-reconciliation
           (:error/type (ex-data wrong-secret-error))))
    (is (= :catalog/trust-root-reconciliation
           (:error/type (ex-data root-error))))
    (is (empty? @calls))
    (is (true? @(:runtime/active? runtime)))
    (is (= (:kernel/root (coordinator/read-kernel-state runtime))
           (:kernel/root (coordinator/restore-state log))))))

(deftest s7-exact-coordinator-identity-is-the-writer-authority
  (let [log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        copied (assoc runtime :copied? true)
        offset (journal/last-offset log)]
    (coordinator/close-coordinator! copied)
    (is (= {:status :recorded}
           (coordinator/submit-command!
            runtime {:command/type :audit/record :record {:source :exact-writer}}
            "s7-exact-writer")))
    (doseq [candidate [copied (coordinator/coordinator log)]]
      (let [error (try
                    (coordinator/submit-command!
                     candidate {:command/type :audit/record
                                :record {:source :forged-writer}}
                     (str "s7-forged-writer:" (hash candidate)))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :coordinator/stale-runtime (:error/type (ex-data error))))))
    (is (> (journal/last-offset log) offset))
    (coordinator/close-coordinator! runtime)
    (let [raw-restart (coordinator/coordinator log)
          error (try
                  (coordinator/submit-command!
                   raw-restart {:command/type :audit/record
                                :record {:source :raw-reclaim}}
                   "s7-raw-reclaim")
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :coordinator/stale-runtime (:error/type (ex-data error)))))
    (let [restarted (coordinator/trusted-coordinator log [catalog]
                                                     bootstrap-secret)]
      (is (= {:status :recorded}
             (coordinator/submit-command!
              restarted {:command/type :audit/record
                         :record {:source :trusted-restart}}
              "s7-trusted-restart"))))))

(deftest s7-checkpoints-must-match-a-journal-anchor-and-prefix
  (let [{:keys [runtime journal]} (fixture-runtime)
        checkpoint (coordinator/create-checkpoint!
                    runtime :s7-checkpoint 7)
        original-state (:state checkpoint)
        forged-state (-> original-state
                         (update :audit conj {:audit/type :forged})
                         (assoc :kernel/root nil))
        forged-state (assoc forged-state :kernel/root
                            (kernel/state-root forged-state))
        forged (-> checkpoint
                   (assoc :state forged-state
                          :kernel/root (:kernel/root forged-state))
                   (dissoc :checkpoint/hash))
        forged (assoc forged :checkpoint/hash (canonical/sha256 forged))
        before (coordinator/read-kernel-state runtime)
        error (try
                (coordinator/trusted-coordinator
                 journal forged [catalog] bootstrap-secret)
                nil
                (catch clojure.lang.ExceptionInfo e e))]
    (is (= :checkpoint/unanchored (:error/type (ex-data error))))
    (is (= before (coordinator/read-kernel-state runtime)))
    (is (true? @(:runtime/active? runtime)))
    (let [restarted (coordinator/trusted-coordinator
                     journal checkpoint [catalog] bootstrap-secret)]
      (is (= (coordinator/restore-state journal)
             (coordinator/read-kernel-state restarted))))))

(deftest s7-recovery-effect-entry-requires-a-live-exact-dispatcher
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ _] nil)
                   (recover! [_ _] (swap! calls inc) {:status :recovered})
                   (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s7-ingress-g :s7-ingress-a)
    (let [plan {:recovery/id :s7-untrusted-recovery
                :generation/id :s7-ingress-g :activation/id :s7-ingress-a
                :lease-ids #{:lease/shared}
                :recovery/graph {:step #{}}}
          tokens {:step {:recovery/id :effect :adapter :mock
                         :handler :mock/release}}
          untrusted (dispatcher/dispatcher runtime {:mock boundary} {})
          before (coordinator/read-kernel-state runtime)
          error (try
                  (recovery/execute-recovery! runtime untrusted plan tokens)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :dispatcher/capability-missing (:error/type (ex-data error))))
      (is (zero? @calls))
      (is (= before (coordinator/read-kernel-state runtime))))
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :s7-untrusted-abort}}
     "s7-untrusted-abort-plan")
    (lifecycle/stage-generation!
     runtime {:generation/id :s7-untrusted-candidate :build/id (:build/id build)
              :activation-ids #{:s7-untrusted-candidate-a} :lease-ids #{}}
     [{:activation/id :s7-untrusted-candidate-a
       :generation/id :s7-untrusted-candidate}]
     "s7-untrusted-candidate")
    (let [untrusted (dispatcher/dispatcher runtime {:mock boundary} {})
          before (coordinator/read-kernel-state runtime)
          abort-error
          (try
            (lifecycle/abort-candidate!
             runtime untrusted :s7-untrusted-abort :s7-untrusted-candidate
             {:recovery/id :s7-untrusted-abort-recovery
              :generation/id :s7-untrusted-candidate
              :activation/id :s7-untrusted-candidate-a
              :lease-ids #{} :recovery/graph {}}
             {} :test "s7-untrusted-abort")
            nil
            (catch clojure.lang.ExceptionInfo e e))]
      (is (= :dispatcher/capability-missing
             (:error/type (ex-data abort-error))))
      (is (= before (coordinator/read-kernel-state runtime)))
      (is (zero? @calls)))
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :s7-untrusted-stop
                        :generation/id :s7-ingress-g
                        :activation/id :s7-ingress-a
                        :lease-ids #{} :root-ids #{}}}
     "s7-untrusted-stop-register")
    (let [untrusted (dispatcher/dispatcher runtime {:mock boundary} {})
          before (coordinator/read-kernel-state runtime)
          stop-error
          (try
            (lifecycle/stop-process!
             runtime untrusted :s7-untrusted-stop
             {:recovery/id :s7-untrusted-stop-token :adapter :mock
              :handler :mock/release}
             "s7-untrusted-stop")
            nil
            (catch clojure.lang.ExceptionInfo e e))]
      (is (= :dispatcher/capability-missing
             (:error/type (ex-data stop-error))))
      (is (= before (coordinator/read-kernel-state runtime)))
      (is (zero? @calls)))
    (doseq [command [{:command/type :recovery/reserve-step
                      :recovery/id :absent :token/id :step}
                     {:command/type :recovery/step-result
                      :recovery/id :absent :token/id :step
                      :status :succeeded :attempt 1}
                     {:command/type :recovery/complete :recovery/id :absent}
                     {:command/type :recovery/manual :recovery/id :absent}]]
      (is (= :recovery/trusted-ingress-required
             (:error/type
              (ex-data
               (try
                 (coordinator/submit-command!
                  runtime command (str "s7-public-recovery:" (:command/type command)))
                 (catch clojure.lang.ExceptionInfo e e)))))))
    (is (zero? @calls))))

(deftest s7-recovery-reserves-fuel-before-effects-and-terminalizes-preimage-errors
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        failing (reify adapter/BoundaryAdapter
                  (execute! [_ _] nil)
                  (reconcile! [_ _] nil)
                  (recover! [_ _]
                    (swap! calls inc)
                    (throw (ex-info "transient" {:error/type :test/transient})))
                  (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s7-fuel-g :s7-fuel-a)
    (let [dispatch (trusted-dispatcher runtime {:mock failing} {})
          plan {:recovery/id :s7-fuel
                :generation/id :s7-fuel-g :activation/id :s7-fuel-a
                :lease-ids #{:lease/shared} :recovery/graph {:step #{}}}
          tokens {:step (record-recovery-source!
                         runtime :s7-fuel-g :s7-fuel-a :mock :fuel-effect {})}
          plan (attach-test-process-parent! runtime plan (:step tokens))]
      (dotimes [_ 3]
        (is (thrown? clojure.lang.ExceptionInfo
                     (recovery/execute-recovery! runtime dispatch plan tokens))))
      (is (= 3 @calls))
      (is (= 3 (get-in (coordinator/read-kernel-state runtime)
                       [:recoveries :s7-fuel :step-attempts :step])))
      (is (= :manual-reconciliation
             (get-in (coordinator/read-kernel-state runtime)
                     [:recoveries :s7-fuel :status])))
      (is (thrown? clojure.lang.ExceptionInfo
                   (recovery/execute-recovery! runtime dispatch plan tokens)))
      (is (= 3 @calls))
      (finish-test-process-parent! runtime plan))
    (let [_ (stage-candidate! runtime build :s7-handler-g :s7-handler-a)
          _ (coordinator/submit-command!
             runtime {:command/type :transition/plan
                      :transition {:transition/id :s7-handler-transition}}
             "s7-handler-transition")
          boundary (adapter/mock-adapter)
          dispatch (trusted-dispatcher runtime {:mock boundary} {})
          plan {:recovery/id :s7-handler-manual
                :generation/id :s7-handler-g :activation/id :s7-handler-a
                :lease-ids #{:lease/shared} :recovery/graph {:step #{}}}
          tokens {:step (record-recovery-source!
                         runtime :s7-handler-g :s7-handler-a :mock :custom-effect {}
                         :custom/unregistered)}
          _ (submit-recovery-admission!
             dispatch {:command/type :transition/change-status
                       :transition/id :s7-handler-transition
                       :status :aborting
                       :candidate-generation :s7-handler-g
                       :recovery (assoc plan :recovery/tokens tokens)
                       :failure :test}
             "s7-handler-aborting")
          error (try
                  (recovery/execute-recovery! runtime dispatch plan tokens)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :recovery/registry-required (:error/type (ex-data error))))
      (is (= :manual-reconciliation
             (get-in (coordinator/read-kernel-state runtime)
                     [:recoveries :s7-handler-manual :status])))
      (coordinator/submit-command!
       runtime {:command/type :transition/change-status
                :transition/id :s7-handler-transition
                :status :manual-reconciliation}
       "s7-handler-transition-manual"))
    (let [concurrent-calls (atom 0)
          entered (promise)
          continue (promise)
          boundary
          (reify adapter/BoundaryAdapter
            (execute! [_ _] nil)
            (reconcile! [_ _] nil)
            (recover! [_ token]
              (swap! concurrent-calls inc)
              (deliver entered true)
              @continue
              (adapter/recovery-outcome token :recovered))
            (inspect! [_ _] nil))
          dispatch (trusted-dispatcher runtime {:concurrent boundary} {})
          plan {:recovery/id :s7-concurrent-reservation
                :generation/id :s7-fuel-g :activation/id :s7-fuel-a
                :lease-ids #{:lease/shared} :recovery/graph {:step #{}}}
          tokens {:step (record-recovery-source!
                         runtime :s7-fuel-g :s7-fuel-a :concurrent
                         :concurrent-effect {})}
          plan (attach-test-process-parent! runtime plan (:step tokens))
          first-run (future
                      (recovery/execute-recovery! runtime dispatch plan tokens))]
      (is (= true (deref entered 5000 ::timeout)))
      (let [second-run (future
                         (recovery/execute-recovery! runtime dispatch plan tokens))]
        (is (= ::timeout (deref second-run 50 ::timeout)))
        (deliver continue true)
        (is (= :recovered
               (get-in (deref first-run 5000 ::timeout)
                       [0 1 :recovery/status])))
        (is (= :recovered
               (get-in (deref second-run 5000 ::timeout)
                       [0 1 :recovery/status]))))
      (is (= 1 @concurrent-calls))
      (finish-test-process-parent! runtime plan))))

(deftest s7-recovery-token-preimages-survive-restart-without-runtime-token-input
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        dispatch (trusted-dispatcher runtime {:mock boundary} {})]
    (stage-and-activate! runtime build :s7-token-g :s7-token-a)
    (let [plan {:recovery/id :s7-token-recovery
                :generation/id :s7-token-g :activation/id :s7-token-a
                :lease-ids #{:lease/shared} :recovery/graph {:step #{}}}
          tokens {:step (record-recovery-source!
                         runtime :s7-token-g :s7-token-a :mock :durable-effect
                         {:idempotency-key "s7-durable-token"})}
          plan (attach-test-process-parent! runtime plan (:step tokens))
          missing-error
          (try
            (dispatcher/submit-recovery-command!
             dispatch {:command/type :recovery/plan
                       :recovery (assoc plan :recovery/id :s7-missing-token)}
             "s7-missing-token")
            nil
            (catch clojure.lang.ExceptionInfo e e))
          crash (try
                  (binding [checkpoint/*checkpoint-hook*
                            (fn [point _]
                              (when (= :recovery/planned point)
                                (throw (Error. "crash after durable plan"))))]
                    (checkpoint/reached! :recovery/planned
                                         {:recovery/id :s7-token-recovery})
                    (recovery/execute-recovery! runtime dispatch plan tokens))
                  nil
                  (catch Error e e))]
      (is (= :recovery/session-required
             (:error/type (ex-data missing-error))))
      (is (nil? (get-in (coordinator/read-kernel-state runtime)
                        [:recoveries :s7-missing-token])))
      (is (instance? Error crash))
      (let [durable-tokens
            (get-in (coordinator/read-kernel-state runtime)
                    [:recoveries :s7-token-recovery :recovery/tokens])]
        (is (= #{:step} (set (keys durable-tokens))))
        (is (= (get-in (coordinator/read-kernel-state runtime)
                       [:processes [:recovery-test-parent :s7-token-recovery]
                        :start/provenance :recovery-token
                        :payload :external-ref])
               (get-in durable-tokens [:step :payload :external-ref])))
        (coordinator/close-coordinator! runtime)
        (let [restarted (coordinator/trusted-coordinator journal [catalog]
                                                         bootstrap-secret)
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {:mock boundary} :policies {}
                       :bootstrap-secret bootstrap-secret})
              state (coordinator/read-kernel-state restarted)]
          (is (empty? (:errors report)))
          (is (= durable-tokens
                 (get-in state
                         [:recoveries :s7-token-recovery :recovery/tokens])))
          (is (= :completed
                 (get-in state [:recoveries :s7-token-recovery :status])))
          (is (progress/quiescent? state)))))))

(deftest s7-drain-timeout-policies-have-total-kernel-and-oracle-semantics
  (doseq [[policy expected]
          [[:cancel :retained]
           [:manual-reconciliation :manual-reconciliation]
           [:revoke :revoked]]]
    (testing (name policy)
      (let [{:keys [runtime journal build]} (fixture-runtime)
            generation-id (keyword (str "s7-drain-" (name policy)))
            activation-id (keyword (str "s7-drain-a-" (name policy)))]
        (lifecycle/stage-generation!
         runtime {:generation/id generation-id :build/id (:build/id build)
                  :activation-ids #{activation-id} :lease-ids #{}
                  :deadline 1 :timeout-policy policy}
         [{:activation/id activation-id :generation/id generation-id}]
         (str "s7-drain-stage:" policy))
        (lifecycle/cutover! runtime generation-id nil
                            (str "s7-drain-active:" policy))
        (coordinator/submit-command!
         runtime {:command/type :generation/drain :generation/id generation-id
                  :reason :test :deadline 1 :timeout-policy policy}
         (str "s7-drain-start:" policy))
        (coordinator/submit-command!
         runtime {:command/type :progress/timeout :kind :drain
                  :id generation-id :now 1}
         (str "s7-drain-timeout:" policy))
        (let [state (assert-journal-effect-fold! runtime)]
          (is (= expected
                 (get-in state [:generations generation-id
                                :generation/status])))
          (is (= expected
                 (get-in state [:activations activation-id :status])))
          (is (nil? (:active-generation state)))
          (is (kernel/valid-state? state))
          (is (progress/quiescent? state))
          (is (= (equivalence/kernel-effect-observable state)
                 (equivalence/journal-effect-observable
                  (mapcat :events (journal/read-batches journal 0 nil))))))))))

(deftest s7-catalog-shape-gate-never-realizes-lazy-input
  (let [log (journal/memory-journal)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        effects (atom 0)
        lazy-catalogs (map (fn [value] (swap! effects inc) value) [catalog])
        nested-lazy [(map (fn [value] (swap! effects inc) value) [catalog])]
        attempt (fn [catalogs secret]
                  (try
                    (coordinator/trusted-coordinator log catalogs secret)
                    nil
                    (catch clojure.lang.ExceptionInfo e e)))]
    (is (= :catalog/trust-root-reconciliation
           (:error/type
            (ex-data (attempt lazy-catalogs
                              "wrong-bootstrap-authority-2026-08-17")))))
    (is (zero? @effects))
    (is (= :catalog/non-strict-input
           (:error/type (ex-data (attempt lazy-catalogs bootstrap-secret)))))
    (is (zero? @effects))
    (is (= :catalog/trust-root-reconciliation
           (:error/type
            (ex-data (attempt nested-lazy
                              "wrong-bootstrap-authority-2026-08-17")))))
    (is (zero? @effects))
    (is (= :kernel/non-strict-edn
           (:error/type (ex-data (attempt nested-lazy bootstrap-secret)))))
    (is (zero? @effects))
    (is (true? @(:runtime/active? runtime)))))

(deftest public-recover-token-cannot-effect-without-durable-reservation
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ _] nil)
                   (recover! [_ _] (swap! calls inc) {:status :recovered})
                   (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s8-direct-g :s8-direct-a)
    (let [dispatch (trusted-dispatcher runtime {:s8 boundary} {})
          token (record-recovery-source! runtime :s8-direct-g :s8-direct-a
                                         :s8 :s8-direct-token {})
          plan {:recovery/id :s8-direct-recovery
                :generation/id :s8-direct-g :activation/id :s8-direct-a
                :lease-ids #{:lease/shared}
                :recovery/graph {:step #{}}}]
      (doseq [args [[:absent :step 1]
                    [:s8-direct-recovery :step 1]]]
        (is (= :recovery/session-required
               (:error/type
                (ex-data
                 (try (apply dispatcher/recover-token! dispatch args)
                      (catch clojure.lang.ExceptionInfo e e)))))))
      (is (zero? @calls))
      (is (= :recovery/session-required
             (:error/type
              (ex-data
               (try (dispatcher/submit-recovery-command!
                     dispatch {:command/type :recovery/plan
                               :recovery (assoc plan :recovery/tokens {:step token})}
                     "s8-direct-plan")
                    (catch clojure.lang.ExceptionInfo e e))))))
      (is (zero? @calls))
      (is (nil? (get-in (coordinator/read-kernel-state runtime)
                        [:recoveries :s8-direct-recovery]))))))

(deftest public-recovery-plan-and-nested-abort-require-trusted-admission
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-candidate! runtime build :s8-public-g :s8-public-a)
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :s8-public-t}}
     "s8-public-transition")
    (let [offset (journal/last-offset (:journal runtime))]
     (doseq [command [{:command/type :recovery/plan
                      :recovery {:recovery/id :s8-public-r
                                 :generation/id :s8-public-g
                                 :activation/id :s8-public-a
                                 :lease-ids #{:lease/shared}
                                 :recovery/graph {}}}
                     {:command/type :transition/change-status
                      :transition/id :s8-public-t :status :aborting
                      :candidate-generation :s8-public-g
                      :recovery {:recovery/id :s8-public-r
                                 :generation/id :s8-public-g
                                 :activation/id :s8-public-a
                                 :lease-ids #{:lease/shared}
                                 :recovery/graph {}}}]]
      (is (= :recovery/trusted-admission-required
             (:error/type
              (ex-data
               (try (coordinator/submit-command! runtime command
                                                  (str "s8-public:" (hash command)))
                    (catch clojure.lang.ExceptionInfo e e)))))))
     (is (= offset (journal/last-offset (:journal runtime)))))
    (is (nil? (get-in (coordinator/read-kernel-state runtime)
                      [:recoveries :s8-public-r])))))

(deftest candidate-recovery-cannot-use-production-token-and-stage-fence
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        raw (reify adapter/BoundaryAdapter
              (execute! [_ _] nil)
              (reconcile! [_ _] nil)
              (recover! [_ _] (swap! calls inc) {:status :recovered})
              (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s8-production-g :s8-production-a)
    (let [production-token
          (record-recovery-source! runtime :s8-production-g :s8-production-a
                                   :s8-prod :s8-production-token {})
          current-fence (:fence (coordinator/read-kernel-state runtime))]
      (is (= :generation/manifest-mismatch
             (:error/type
              (ex-data
               (try
                 (coordinator/submit-command!
                  runtime {:command/type :generation/stage
                           :generation {:generation/id :s8-bad-fence
                                        :build/id (:build/id build)
                                        :activation-ids #{:s8-bad-fence-a}
                                        :lease-ids #{} :fence (dec current-fence)}
                           :activations [{:activation/id :s8-bad-fence-a
                                         :generation/id :s8-bad-fence}]}
                  "s8-bad-fence")
                 (catch clojure.lang.ExceptionInfo e e))))))
      (lifecycle/stage-generation!
       runtime {:generation/id :s8-candidate-g :build/id (:build/id build)
                :activation-ids #{:s8-candidate-a} :lease-ids #{}}
       [{:activation/id :s8-candidate-a :generation/id :s8-candidate-g}]
       "s8-candidate-stage")
      (let [dispatch (trusted-dispatcher
                      runtime {:s8-prod (adapter/production-adapter raw)} {})
            error (try
                    (recovery/execute-recovery!
                     runtime dispatch
                     (attach-test-process-parent!
                      runtime
                      {:recovery/id :s8-cross-r
                       :generation/id :s8-candidate-g
                       :activation/id :s8-candidate-a
                       :lease-ids #{} :recovery/graph {:step #{}}}
                      production-token)
                     {:step production-token})
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :process/start-provenance
               (:error/type (ex-data error))))
        (is (zero? @calls))
        (is (nil? (get-in (coordinator/read-kernel-state runtime)
                          [:recoveries :s8-cross-r])))))))

(deftest domain-bound-recover-and-inspect-reject-cross-domain-input
  (let [calls (atom [])
        raw (reify adapter/BoundaryAdapter
              (execute! [_ _] nil)
              (reconcile! [_ _] nil)
              (recover! [_ _] (swap! calls conj :recover) {:status :ok})
              (inspect! [_ _] (swap! calls conj :inspect) {:alive? true}))
        production (adapter/production-adapter raw)]
    (doseq [effect [#(adapter/recover! production {:domain :candidate})
                    #(adapter/inspect! production {:domain :candidate
                                                   :external-ref :x})]]
      (is (= :adapter/domain-rejected
             (:error/type
              (ex-data (try (effect)
                            (catch clojure.lang.ExceptionInfo e e)))))))
    (is (empty? @calls))))

(deftest checkpoint-anchor-is-private-and-noncurrent-schema-is-rejected
  (let [{:keys [runtime journal]} (fixture-runtime)
        state (coordinator/read-kernel-state runtime)
        offset (journal/last-offset journal)
        forged {:checkpoint/id :s8-forged
                :checkpoint/hash "attacker"
                :kernel/root (:kernel/root state)
                :journal/offset (:journal/offset state)
                :schema/version kernel/checkpoint-schema-version
                :bootstrap/authority-id "attacker"
                :catalog-trust-root/id "attacker"}]
    (is (= :checkpoint/trusted-ingress-required
           (:error/type
            (ex-data
             (try (coordinator/submit-command!
                   runtime {:command/type :checkpoint/anchor
                            :checkpoint forged} "s8-forged-anchor")
                  (catch clojure.lang.ExceptionInfo e e))))))
    (is (= offset (journal/last-offset journal)))
    (is (= 4 kernel/checkpoint-schema-version))
    (is (= offset (journal/last-offset journal)))
    (let [checkpoint (coordinator/create-checkpoint!
                      runtime :s8-current 8)
          future (-> checkpoint
                     (assoc :schema/version 999)
                     (dissoc :checkpoint/hash))
          future (assoc future :checkpoint/hash (canonical/sha256 future))]
      (is (not-any? #(contains? (:state checkpoint) %)
                    [:borrow-index :lease-owner-index
                     :pending-intent-ids :root-pin-counts]))
      (is (= :checkpoint/schema-unsupported
             (:error/type
              (ex-data
               (try (coordinator/trusted-coordinator
                     journal future [catalog] bootstrap-secret)
                    (catch clojure.lang.ExceptionInfo e e)))))))))

(deftest schema-2-anchor-replay-fails-without-mutating-journal
  (let [{:keys [runtime journal]} (fixture-runtime)
        state (coordinator/read-kernel-state runtime)
        offset (journal/last-offset journal)
        trust (:catalog-trust-root state)
        anchor {:checkpoint/id :schema-2-anchor
                :checkpoint/hash "schema-2-checkpoint-hash"
                :kernel/root (:kernel/root state)
                :journal/offset offset
                :schema/version 2
                :bootstrap/authority-id (:bootstrap/authority-id trust)
                :catalog-trust-root/id (:catalog-trust-root/id trust)}
        command {:command/type :checkpoint/anchor :checkpoint anchor}
        reply {:checkpoint/id (:checkpoint/id anchor)
               :checkpoint/hash (:checkpoint/hash anchor)
               :status :anchored}
        request-key "schema-2-anchor"
        bodies [{:event/type :checkpoint/anchored
                 :checkpoint/id (:checkpoint/id anchor)
                 :checkpoint/hash (:checkpoint/hash anchor)
                 :kernel/root (:kernel/root anchor)
                 :journal/offset (:journal/offset anchor)
                 :schema/version (:schema/version anchor)
                 :bootstrap/authority-id (:bootstrap/authority-id anchor)
                 :catalog-trust-root/id (:catalog-trust-root/id anchor)}
                {:event/type :request/committed
                 :request-key request-key :reply reply :command command}]
        events (mapv (fn [index body]
                       (assoc body
                              :event/id (canonical/content-id
                                         :event {:request-key request-key
                                                 :index index :event body})
                              :event/schema 1))
                     (range) bodies)
        batch {:journal/format-version journal/journal-format-version
               :batch/id (journal/batch-id request-key events)
               :request-key request-key :expected-offset offset
               :events events :reply reply}]
    (is (= :appended (:status (journal/append-batch! journal batch))))
    (let [before (journal/read-batches journal 0 nil)
          error (try
                  (coordinator/restore-state journal)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :journal/unproducible-batch (:error/type (ex-data error))))
      (is (= :checkpoint/anchor-state-schema
             (:error/type (ex-data (.getCause error)))))
      (is (= before (journal/read-batches journal 0 nil))))))

(deftest invalid-recovery-result-manualizes-without-repeating-effect
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        invalid (reify adapter/BoundaryAdapter
                  (execute! [_ _] nil)
                  (reconcile! [_ _] nil)
                  (recover! [_ _] (swap! calls inc) (Object.))
                  (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s8-invalid-g :s8-invalid-a)
    (let [token (record-recovery-source!
                 runtime :s8-invalid-g :s8-invalid-a :invalid :s8-invalid-token {})
          dispatch (trusted-dispatcher runtime {:invalid invalid} {})
          plan {:recovery/id :s8-invalid-r
                :generation/id :s8-invalid-g :activation/id :s8-invalid-a
                :lease-ids #{:lease/shared} :recovery/graph {:step #{}}}
          plan (attach-test-process-parent! runtime plan token)]
      (dotimes [_ 2]
        (is (thrown? clojure.lang.ExceptionInfo
                     (recovery/execute-recovery! runtime dispatch plan
                                                 {:step token}))))
      (is (= 1 @calls))
      (is (= :manual-reconciliation
             (get-in (coordinator/read-kernel-state runtime)
                     [:recoveries :s8-invalid-r :status])))
      (is (empty? (get-in (coordinator/read-kernel-state runtime)
                          [:recoveries :s8-invalid-r :step-reservations])))
      (finish-test-process-parent! runtime plan))))

(deftest failed-candidate-abort-retry-uses-persisted-normalized-preimage
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        fail-once? (atom true)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ _] nil)
                   (recover! [_ token]
                     (swap! calls inc)
                     (when (compare-and-set! fail-once? true false)
                       (throw (ex-info "transient" {:error/type :test/transient})))
                     (adapter/recovery-outcome token :recovered))
                   (inspect! [_ _] nil))]
    (lifecycle/stage-generation!
     runtime {:generation/id :s8-abort-g :build/id (:build/id build)
              :activation-ids #{:s8-abort-a} :lease-ids #{}}
     [{:activation/id :s8-abort-a :generation/id :s8-abort-g}]
     "s8-abort-stage")
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :s8-abort-t}}
     "s8-abort-plan")
    (coordinator/submit-command!
     runtime {:command/type :transition/change-status
              :transition/id :s8-abort-t :status :applying}
     "s8-abort-applying")
    (let [token (record-recovery-source!
                 runtime :s8-abort-g :s8-abort-a :s8-abort
                 :s8-abort-token {})
          dispatch (trusted-dispatcher runtime {:s8-abort boundary} {})
          plan {:recovery/id :s8-abort-r :generation/id :s8-abort-g
                :activation/id :s8-abort-a :lease-ids #{}
                :recovery/graph {:step #{}}}]
      (is (thrown? clojure.lang.ExceptionInfo
                   (lifecycle/abort-candidate!
                    runtime dispatch :s8-abort-t :s8-abort-g plan {:step token}
                    :test "s8-abort")))
      (is (= :recovery-failed
             (get-in (coordinator/read-kernel-state runtime)
                     [:transitions :s8-abort-t :status])))
      ;; Supplying the original raw preimage is harmless: the retry references
      ;; the already-normalized durable Recovery record.
      (is (= {:transition/id :s8-abort-t :status :aborted}
             (lifecycle/abort-candidate!
              runtime dispatch :s8-abort-t :s8-abort-g plan {:step token}
              :test "s8-abort-retry")))
      (is (= 2 @calls))
      (is (= :completed
             (get-in (coordinator/read-kernel-state runtime)
                     [:recoveries :s8-abort-r :status])))
      (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))
      (is (progress/quiescent? (coordinator/read-kernel-state runtime))))))

(deftest supervisor-completes-recovery-failed-transition-after-recovery-pass
  (let [{:keys [runtime journal build]} (fixture-runtime)
        calls (atom 0)
        fail-once? (atom true)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ _] nil)
                   (recover! [_ token]
                     (swap! calls inc)
                     (when (compare-and-set! fail-once? true false)
                       (throw (ex-info "transient" {:error/type :test/transient})))
                     (adapter/recovery-outcome token :recovered))
                   (inspect! [_ _] nil))]
    (lifecycle/stage-generation!
     runtime {:generation/id :s8-supervisor-g :build/id (:build/id build)
              :activation-ids #{:s8-supervisor-a} :lease-ids #{}}
     [{:activation/id :s8-supervisor-a :generation/id :s8-supervisor-g}]
     "s8-supervisor-stage")
    (coordinator/submit-command!
     runtime {:command/type :transition/plan
              :transition {:transition/id :s8-supervisor-t}}
     "s8-supervisor-plan")
    (coordinator/submit-command!
     runtime {:command/type :transition/change-status
              :transition/id :s8-supervisor-t :status :applying}
     "s8-supervisor-applying")
    (let [token (record-recovery-source!
                 runtime :s8-supervisor-g :s8-supervisor-a :s8-supervisor
                 :s8-supervisor-token {})
          dispatch (trusted-dispatcher runtime {:s8-supervisor boundary} {})
          plan {:recovery/id :s8-supervisor-r
                :generation/id :s8-supervisor-g
                :activation/id :s8-supervisor-a :lease-ids #{}
                :recovery/graph {:step #{}}}]
      (is (thrown? clojure.lang.ExceptionInfo
                   (lifecycle/abort-candidate!
                    runtime dispatch :s8-supervisor-t :s8-supervisor-g
                    plan {:step token} :test "s8-supervisor-abort"))))
    (coordinator/close-coordinator! runtime)
    (let [restarted (coordinator/trusted-coordinator journal [catalog]
                                                     bootstrap-secret)
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:s8-supervisor boundary}
                   :policies {} :bootstrap-secret bootstrap-secret})
          state (coordinator/read-kernel-state restarted)]
      (is (empty? (:errors report)))
      (is (empty? (:manual report)))
      (is (= 2 @calls))
      (is (= :completed (get-in state [:recoveries :s8-supervisor-r :status])))
      (is (= :aborted (get-in state [:transitions :s8-supervisor-t :status])))
      (is (= :released
             (get-in state [:generations :s8-supervisor-g :generation/status])))
      (is (kernel/valid-state? state))
      (is (progress/quiescent? state)))))

(deftest coordinator-close-waits-for-supervisor-inspection
  (let [{:keys [runtime build]} (fixture-runtime)
        entered (promise)
        continue (promise)
        exited? (atom false)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ _] nil)
                   (recover! [_ _] nil)
                   (inspect! [_ _]
                     (deliver entered true)
                     @continue
                     (reset! exited? true)
                     {:alive? true}))]
    (acquire-physical-lease!
     runtime build {:lease/id :s8-inspect-lease :adapter :blocking
                    :external-ref :s8-external
                    :recovery-key "s8-inspect-lease"})
    (lifecycle/stage-generation!
     runtime {:generation/id :s8-inspect-g :build/id (:build/id build)
              :activation-ids #{:s8-inspect-a}
              :lease-ids #{:s8-inspect-lease}}
     [{:activation/id :s8-inspect-a :generation/id :s8-inspect-g}]
     "s8-inspect-stage")
    (coordinator/submit-command!
     runtime {:command/type :generation/activate :generation/id :s8-inspect-g}
     "s8-inspect-active")
    (let [inspection (future
                       (try
                         (supervisor/recover-runtime!
                          {:runtime runtime :adapters {:blocking boundary}
                           :policies {} :bootstrap-secret bootstrap-secret})
                         (catch Exception error error)))]
      (is (= true (deref entered 5000 ::timeout)))
      (let [closing (future (coordinator/close-coordinator! runtime))]
        (is (= ::timeout (deref closing 100 ::timeout)))
        (is (false? @exited?))
        (deliver continue true)
        (is (not= ::timeout (deref closing 5000 ::timeout)))
        (is (true? @exited?)))
      (is (not= ::timeout (deref inspection 5000 ::timeout))))))

(deftest host-number-is-rejected-before-code-executes
  (let [{:keys [runtime journal]} (fixture-runtime)
        calls (atom 0)
        comparator-calls (atom 0)
        hostile (proxy [Number] []
                  (intValue [] 1)
                  (longValue [] 1)
                  (floatValue [] 1.0)
                  (doubleValue [] 1.0)
                  (toString [] (swap! calls inc) "1"))
        custom-sorted
        (sorted-map-by (fn [a b] (swap! comparator-calls inc) (compare a b))
                       :a 1 :b 2)
        offset (journal/last-offset journal)]
    (reset! comparator-calls 0)
    (is (number? hostile))
    (is (false? (canonical/edn-value? hostile)))
    (is (false? (canonical/strict-edn-value? hostile)))
    (is (false? (canonical/strict-edn-value? custom-sorted)))
    (is (zero? @comparator-calls))
    (is (= :kernel/raw-handle
           (:error/type
            (ex-data
             (try (coordinator/submit-command!
                   runtime {:command/type :audit/record
                            :record {:hostile hostile}}
                   "s8-host-number")
                  (catch clojure.lang.ExceptionInfo e e))))))
    (is (zero? @calls))
    (is (= offset (journal/last-offset journal)))
    (is (= :kernel/raw-handle
           (:error/type
            (ex-data
             (try (coordinator/submit-command!
                   runtime {:command/type :audit/record
                            :record {:audit/type :s9/request-key-gate}}
                   hostile)
                  (catch clojure.lang.ExceptionInfo e e))))))
    (is (zero? @calls))
    (is (= offset (journal/last-offset journal)))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest acknowledged-file-journal-batch-survives-fresh-reload
  (let [path (.toString (Files/createTempFile
                         "cordure-s8-frame" ".edn"
                         (make-array FileAttribute 0)))
        first-log (journal/file-journal path)
        runtime (coordinator/trusted-coordinator first-log [catalog]
                                                 bootstrap-secret)]
    (is (= {:status :recorded}
           (coordinator/submit-command!
            runtime {:command/type :audit/record
                     :record {:audit/type :s8/frame :value 42}}
            "s8-acknowledged-batch")))
    (let [ack-offset (journal/last-offset first-log)]
      (coordinator/close-coordinator! runtime)
      (let [fresh-log (journal/file-journal path)
            restarted (coordinator/trusted-coordinator fresh-log [catalog]
                                                       bootstrap-secret)]
        (is (= ack-offset (journal/last-offset fresh-log)))
        (is (= {:status :recorded}
               (:reply (journal/batch-by-request fresh-log
                                                 "s8-acknowledged-batch"))))
        (is (= 1 (count (get-in (coordinator/read-kernel-state restarted)
                                [:audit]))))
        (is (kernel/valid-state?
             (coordinator/read-kernel-state restarted)))))))

(deftest recovery-result-and-complete-require-consumed-reservation
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :s9-control-g :s9-control-a)
    (let [token (record-recovery-source! runtime :s9-control-g :s9-control-a
                                         :mock :s9-control-token {})
          dispatch (trusted-dispatcher runtime {:mock boundary} {})
          plan (attach-test-process-parent!
                runtime {:recovery/id :s9-control-r
                         :generation/id :s9-control-g
                         :activation/id :s9-control-a
                         :lease-ids #{:lease/shared}
                         :recovery/graph {:step #{}}}
                token)
          session (open-recovery-session! dispatch :s9-control-r)
          offset (journal/last-offset journal)]
      (try
        (doseq [command [{:command/type :recovery/step-result
                          :recovery/id :s9-control-r :token/id :step
                          :status :succeeded :attempt nil :result {:forged true}}
                         {:command/type :recovery/complete
                          :recovery/id :s9-control-r :result []}]]
          (is (thrown? clojure.lang.ExceptionInfo
                       (dispatcher/submit-recovery-command!
                        dispatch session command
                        (str "s9-forged:" (:command/type command))))))
        (is (= offset (journal/last-offset journal)))
        (is (= :pending (get-in (coordinator/read-kernel-state runtime)
                                [:recoveries :s9-control-r :status])))
        (dispatcher/submit-recovery-command!
         dispatch session {:command/type :recovery/manual
                           :recovery/id :s9-control-r
                           :reason :operator-test :evidence {}}
         "s9-control-manual")
        (is (thrown? clojure.lang.ExceptionInfo
                     (dispatcher/submit-recovery-command!
                      dispatch session {:command/type :recovery/complete
                                        :recovery/id :s9-control-r :result []}
                      "s9-control-manual-complete")))
        (is (= :manual-reconciliation
               (get-in (coordinator/read-kernel-state runtime)
                       [:recoveries :s9-control-r :status])))
        (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))
        (finally
          (close-recovery-session! session)
          (finish-test-process-parent! runtime plan))))))

(deftest free-floating-authentic-recovery-has-zero-effects
  (let [{:keys [runtime build journal]} (fixture-runtime)
        calls (atom 0)
        raw (reify adapter/BoundaryAdapter
              (execute! [_ _] nil)
              (reconcile! [_ _] nil)
              (recover! [_ _] (swap! calls inc) {:status :recovered})
              (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s9-free-g :s9-free-a)
    (let [token (record-recovery-source! runtime :s9-free-g :s9-free-a
                                         :free :s9-free-token {})
          dispatch (trusted-dispatcher runtime {:free raw} {})
          offset (journal/last-offset journal)
          error (try
                  (recovery/execute-recovery!
                   runtime dispatch
                   {:recovery/id :s9-free-r :generation/id :s9-free-g
                    :activation/id :s9-free-a :lease-ids #{:lease/shared}
                    :recovery/graph {:step #{}}}
                   {:step token})
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :recovery/parent-authority (:error/type (ex-data error))))
      (is (zero? @calls))
      (is (= offset (journal/last-offset journal)))
      (is (nil? (get-in (coordinator/read-kernel-state runtime)
                        [:recoveries :s9-free-r]))))))

(deftest metadata-and-hostile-printer-bindings-cannot-corrupt-durability
  (let [path (.toString (Files/createTempFile
                         "cordure-s9-frame" ".edn"
                         (make-array FileAttribute 0)))
        checkpoint-path (.toString (Files/createTempFile
                                    "cordure-s9-checkpoint" ".edn"
                                    (make-array FileAttribute 0)))
        log (journal/file-journal path)
        runtime (coordinator/trusted-coordinator log [catalog] bootstrap-secret)
        offset (journal/last-offset log)
        hostile (with-meta {:audit/type :s9/metadata} {:host (Object.)})]
    (is (= :kernel/raw-handle
           (:error/type
            (ex-data
             (try (coordinator/submit-command!
                   runtime {:command/type :audit/record :record hostile}
                   "s9-metadata")
                  (catch clojure.lang.ExceptionInfo e e))))))
    (is (= offset (journal/last-offset log)))
    (binding [*print-meta* true *print-length* 1 *print-level* 1
              *print-namespace-maps* true *print-readably* true]
      (coordinator/submit-command!
       runtime {:command/type :audit/record
                :record {:audit/type :s9/stable :nested {:a [1 2 3]}}}
       "s9-stable-frame")
      (journal/write-checkpoint!
       checkpoint-path (coordinator/create-checkpoint!
                        runtime :s9-checkpoint 9)))
    (let [ack (journal/last-offset log)
          checkpoint (journal/read-checkpoint checkpoint-path)]
      (coordinator/close-coordinator! runtime)
      (let [fresh (journal/file-journal path)]
        (is (= ack (journal/last-offset fresh)))
        (is (= {:status :recorded}
               (:reply (journal/batch-by-request fresh "s9-stable-frame"))))
        (is (= :s9-checkpoint (:checkpoint/id checkpoint)))))))

(deftest domain-bound-release-and-entity-inspection-reload-kernel-authority
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom [])
        raw (reify adapter/BoundaryAdapter
              (execute! [_ _] nil)
              (reconcile! [_ _] nil)
              (recover! [_ token]
                (swap! calls conj [:recover (:domain token)])
                (adapter/recovery-outcome token :recovered))
              (inspect! [_ external-ref]
                (swap! calls conj [:inspect external-ref])
                (adapter/inspection-outcome
                 external-ref :present
                 {:external-ref external-ref :present? true})))
        lease (acquire-physical-lease!
               runtime build {:lease/id :s9-domain-lease
                              :adapter :s9-domain
                              :handler :mock/release
                              :external-ref "s9-domain-external"
                              :recovery-key "s9-domain-release"})
        dispatch (trusted-dispatcher
                  runtime {:s9-domain (adapter/production-adapter raw)} {})]
    (is (= :inspection/entity-required
           (:error/type
            (ex-data
             (try (dispatcher/inspect-external!
                   dispatch :s9-domain :production "untracked")
                  (catch clojure.lang.ExceptionInfo e e))))))
    (is (empty? @calls))
    (is (= {:external-ref "s9-domain-external" :present? true}
           (get-in (dispatcher/inspect-external!
                    dispatch :lease :s9-domain-lease)
                   [:observation :value])))
    (let [receipt (lifecycle/release-lease!
                   runtime dispatch :s9-domain-lease (:recovery-token lease)
                   "s9-domain-release")]
      (is (= :succeeded (:status receipt)))
      (is (= [[:inspect "s9-domain-external"] [:recover :production]] @calls))
      (is (= :released (get-in (coordinator/read-kernel-state runtime)
                               [:leases :s9-domain-lease :state]))))))

(deftest production-startup-authenticates-before-catalog-seq
  (let [{:keys [runtime journal]} (fixture-runtime)
        effects (atom 0)
        catalogs (lazy-seq (swap! effects inc) (list catalog))]
    (coordinator/close-coordinator! runtime)
    (is (= :catalog/trust-root-reconciliation
           (:error/type
            (ex-data
             (try (supervisor/start-runtime!
                   {:journal journal :trusted-catalogs catalogs
                    :bootstrap-secret "wrong-bootstrap-authority-2026-08-18"})
                  (catch clojure.lang.ExceptionInfo e e))))))
    (is (zero? @effects))))

(deftest candidate-abort-rejects-active-production-generation-before-effect
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :s10-prod-g :s10-prod-a)
    (let [token (record-recovery-source! runtime :s10-prod-g :s10-prod-a
                                         :mock :s10-prod-token {})
          dispatch (trusted-dispatcher runtime {:mock boundary} {})]
      (coordinator/submit-command!
       runtime {:command/type :transition/plan
                :transition {:transition/id :s10-prod-transition}}
       "s10-prod-transition")
      (let [offset (journal/last-offset journal)
            operations @(:operations boundary)
            error (try
                    (lifecycle/abort-candidate!
                     runtime dispatch :s10-prod-transition :s10-prod-g
                     {:recovery/id :s10-prod-abort
                      :generation/id :s10-prod-g
                      :activation/id :s10-prod-a
                      :lease-ids #{:lease/shared}
                      :recovery/graph {(:recovery/id token) #{}}}
                     {(:recovery/id token) token}
                     :forbidden "s10-prod-abort")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :transition/not-candidate (:error/type (ex-data error))))
        (is (= operations @(:operations boundary)))
        (is (= offset (journal/last-offset journal)))
        (is (= :active (get-in (coordinator/read-kernel-state runtime)
                               [:generations :s10-prod-g :generation/status])))))))

(deftest process-stop-rejects-authentic-token-for-different-resource
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :s10-process-g :s10-process-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :s10-process-g :fence])
          grant {:grant/id :s10-process-grant
                 :generation/id :s10-process-g
                 :activation/id :s10-process-a :domain :production
                 :operations #{:process/start} :fence fence}
          intent {:intent/id :s10-process-intent
                  :operation/id :s10-process-operation
                  :generation/id :s10-process-g
                  :activation/id :s10-process-a
                  :grant/id :s10-process-grant :domain :production
                  :adapter :mock :operation :process/start
                  :idempotency-key "s10-process-own" :payload {}
                  :recovery-policy :required :fence fence}
          dispatch (trusted-dispatcher runtime {:mock boundary}
                                               {[:mock :process/start]
                                                :recoverable})]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "s10-process-grant")
      (lifecycle/start-process!
       runtime dispatch
       {:process/id :s10-process :generation/id :s10-process-g
        :activation/id :s10-process-a :lease-ids #{:lease/shared}
        :root-ids #{}}
       intent "s10-process")
      (let [wrong (record-recovery-source!
                   runtime :s10-process-g :s10-process-a
                   :mock :s10-process-wrong {})
            offset (journal/last-offset journal)
            operations @(:operations boundary)]
        (is (= :process/recovery-token-mismatch
               (:error/type
                (ex-data
                 (try (lifecycle/stop-process!
                       runtime dispatch :s10-process wrong "s10-wrong-stop")
                      (catch clojure.lang.ExceptionInfo e e))))))
        (is (= offset (journal/last-offset journal)))
        (is (= operations @(:operations boundary)))
        (is (= :running (get-in (coordinator/read-kernel-state runtime)
                                [:processes :s10-process :status])))
        (lifecycle/stop-process! runtime dispatch :s10-process "s10-own-stop")
        (is (= :stopped (get-in (coordinator/read-kernel-state runtime)
                                [:processes :s10-process :status])))
        (is (empty? @(:operations boundary)))))))

(deftest process-inspection-requires-receipt-provenance-and-durable-intent
  (let [{:keys [runtime build journal]} (fixture-runtime)
        calls (atom 0)
        process-identity (atom nil)
        raw (reify adapter/BoundaryAdapter
              (execute! [_ intent]
                (let [identity (test-process-identity intent 101)]
                  (reset! process-identity identity)
                  (canonical/with-content-id
                   :receipt :receipt/id
                   {:result/version adapter/adapter-result-version
                    :result/type :execute
                    :subject/id (adapter/intent-subject-id intent)
                    :intent/id (:intent/id intent)
                    :operation/id (:operation/id intent)
                    :status :succeeded :external-ref "s10-real-process"
                    :result {:pid 101 :process/identity identity}
                    :recovery-token
                    {:recovery/id :s10-real-process-stop :recovery/type :release
                     :adapter :s10-inspect
                     :handler :process/terminate :handler/version 1
                     :catalog/id (:catalog/id intent) :fence (:fence intent)
                     :payload {:external-ref "s10-real-process"
                               :process/identity identity}}})))
              (reconcile! [_ intent]
                (adapter/reconciliation-outcome intent :unknown))
              (recover! [_ token]
                (adapter/recovery-outcome token :recovered))
              (inspect! [_ ref]
                (swap! calls inc)
                (adapter/inspection-outcome
                 ref :present {:external-ref ref :pid 101 :alive? true
                               :process/identity @process-identity})))]
    (stage-and-activate! runtime build :s10-inspect-g :s10-inspect-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :s10-inspect-g :fence])
          grant {:grant/id :s10-inspect-grant :generation/id :s10-inspect-g
                 :activation/id :s10-inspect-a :domain :production
                 :operations #{:process/start} :fence fence}
          intent {:intent/id :s10-inspect-start
                  :operation/id :s10-inspect-start-operation
                  :generation/id :s10-inspect-g :activation/id :s10-inspect-a
                  :grant/id :s10-inspect-grant :domain :production
                  :adapter :s10-inspect :operation :process/start
                  :idempotency-key "s10-inspect-start" :payload {}
                  :recovery-policy :required :fence fence}
          dispatch (trusted-dispatcher runtime {:s10-inspect raw}
                                               {[:s10-inspect :process/start]
                                                :recoverable})]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "s10-inspect-grant")
      (coordinator/submit-command!
       runtime {:command/type :process/register
                :process {:process/id :s10-shadow :generation/id :s10-inspect-g
                          :activation/id :s10-inspect-a :lease-ids #{}
                          :root-ids #{} :adapter :s10-inspect}}
       "s10-shadow-register")
      (coordinator/submit-command!
       runtime {:command/type :process/change-status
                :process/id :s10-shadow :status :starting}
       "s10-shadow-starting")
      (let [offset (journal/last-offset journal)]
        (is (= :process/raw-external-ref
               (:error/type
                (ex-data
                 (try (coordinator/submit-command!
                       runtime {:command/type :process/change-status
                                :process/id :s10-shadow :status :running
                                :external-ref "not-created-by-cordure"}
                       "s10-shadow-running")
                      (catch clojure.lang.ExceptionInfo e e))))))
        (is (= offset (journal/last-offset journal)))
        (is (thrown? clojure.lang.ExceptionInfo
                     (dispatcher/inspect-external! dispatch :process :s10-shadow)))
        (is (zero? @calls)))
      (lifecycle/start-process!
       runtime dispatch
       {:process/id :s10-real :generation/id :s10-inspect-g
        :activation/id :s10-inspect-a :lease-ids #{} :root-ids #{}}
       intent "s10-real")
      (let [before (coordinator/read-kernel-state runtime)
            result (dispatcher/inspect-external! dispatch :process :s10-real)
            after (coordinator/read-kernel-state runtime)
            new-intents (remove (comp (set (keys (:intents before))) key)
                                (:intents after))]
        (is (= :present (:inspection/status result)))
        (is (= "s10-real-process"
               (get-in result [:observation :external-ref])))
        (is (= 1 @calls))
        (is (= 1 (count new-intents)))
        (is (= :succeeded (:status (val (first new-intents)))))
        (is (some #(= (key (first new-intents)) (:intent/id %))
                  (vals (:receipts after))))))))

(deftest late-command-rejects-wrong-intent-token-before-plan-append
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        app-runtime (reducer/reducer-runtime (root/memory-root-store)
                                             (reducer/application-log))]
    (stage-and-activate! runtime build :s10-late-g :s10-late-a)
    (let [own (record-recovery-source! runtime :s10-late-g :s10-late-a
                                       :mock :s10-late-own {})
          wrong (record-recovery-source! runtime :s10-late-g :s10-late-a
                                         :mock :s10-late-wrong {})
          dispatch (trusted-dispatcher runtime {:mock boundary} {})]
      (coordinator/submit-command!
       runtime {:command/type :run/begin :run/id :s10-late-run}
       "s10-late-run")
      (coordinator/submit-command!
       runtime {:command/type :command/issue :run/id :s10-late-run
                :command {:command/id :s10-late-command
                          :intent/id [:recovery-source-intent :s10-late-own]
                          :lease-ids #{} :root-ids #{}}}
       "s10-late-command")
      (coordinator/submit-command!
       runtime {:command/type :command/complete
                :command/id :s10-late-command :result {}}
       "s10-late-command-complete")
      (coordinator/submit-command!
       runtime {:command/type :run/complete :run/id :s10-late-run}
       "s10-late-run-complete")
      (let [offset (journal/last-offset journal)
            error (try
                    (application/deliver-command-result!
                     runtime app-runtime :unused :s10-late-run
                     {:command/id :s10-late-command
                      :receipt {:recovery-token wrong}}
                     {} :schema/v1 0 dispatch)
                    nil
                    (catch clojure.lang.ExceptionInfo e e))
            state (coordinator/read-kernel-state runtime)]
        (is (= :command/receipt-mismatch (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (nil? (get-in state [:commands :s10-late-command
                                 :late-recovery/id])))
        (is (nil? (get-in state [:recoveries :late-s10-late-command])))
        (is (= :s10-late-own (:recovery/id own)))))))

(deftest durable-representation-is-identical-across-memory-file-and-restart
  (let [effects (atom 0)
        hostile (cons :head (lazy-seq (swap! effects inc) (list :tail)))
        memory-log (journal/memory-journal)
        path (.toString (Files/createTempFile
                         "cordure-s10-unicode" ".edn"
                         (make-array FileAttribute 0)))
        file-log (journal/file-journal path)
        memory-runtime (coordinator/trusted-coordinator
                        memory-log [catalog] bootstrap-secret)
        file-runtime (coordinator/trusted-coordinator
                      file-log [catalog] bootstrap-secret)]
    (doseq [[runtime log suffix]
            [[memory-runtime memory-log "memory"]
             [file-runtime file-log "file"]]]
      (let [offset (journal/last-offset log)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (coordinator/submit-command!
                      runtime {:command/type :audit/record
                               :record {:audit/type :s10/cons
                                        :value hostile}}
                      (str "s10-cons-" suffix))))
        (is (= offset (journal/last-offset log)))))
    (is (zero? @effects))
    (let [value "e\u0301"
          command {:command/type :audit/record
                   :record {:audit/type :s10/unicode :value value}}
          memory-reply (coordinator/submit-command!
                        memory-runtime command "s10-unicode")
          file-reply (coordinator/submit-command!
                      file-runtime command "s10-unicode")]
      (is (= memory-reply file-reply))
      (is (= (:kernel/root (coordinator/read-kernel-state memory-runtime))
             (:kernel/root (coordinator/read-kernel-state file-runtime))))
      (coordinator/close-coordinator! file-runtime)
      (let [fresh (coordinator/trusted-coordinator
                   (journal/file-journal path) [catalog] bootstrap-secret)]
        (is (= value (get-in (coordinator/read-kernel-state fresh)
                             [:audit 0 :value])))))))

(deftest invalid-release-result-manualizes-without-repeating-effect
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        raw (reify adapter/BoundaryAdapter
              (execute! [_ _] nil)
              (reconcile! [_ _] nil)
              (recover! [_ _]
                (swap! calls inc)
                {:status :recovered :host (Object.)})
              (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s10-release-g :s10-release-a)
    (let [lease (acquire-physical-lease!
                 runtime build {:lease/id :s10-invalid-release
                                :adapter :s10-release
                                :external-ref "s10-invalid-release"
                                :recovery-key "s10-invalid-release"})
          dispatch (trusted-dispatcher
                    runtime {:s10-release (adapter/production-adapter raw)} {})]
      (doseq [suffix ["first" "second"]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (lifecycle/release-lease!
                      runtime dispatch :s10-invalid-release
                      (:recovery-token lease) (str "s10-invalid-" suffix)))))
      (let [state (coordinator/read-kernel-state runtime)
            intent-id (get-in state [:leases :s10-invalid-release
                                     :release-intent/id])]
        (is (= 1 @calls))
        (is (= :manual-reconciliation
               (get-in state [:intents intent-id :status])))
        (is (= :orphaned
               (get-in state [:leases :s10-invalid-release :state])))
        (is (kernel/valid-state? state))
        ;; Kernel, independent Journal fold and the physical call counter are
        ;; one Gate for the :intent/manual multi-entity side effect.
        (assert-journal-effect-fold! runtime)
        (is (= 1 @calls))))))

(defn- start-s11-process!
  [runtime build boundary adapter-id process-id]
  (stage-and-activate! runtime build :s11-process-g :s11-process-a)
  (let [fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations :s11-process-g :fence])
        grant {:grant/id :s11-process-grant
               :generation/id :s11-process-g :activation/id :s11-process-a
               :domain :production :operations #{:process/start} :fence fence}
        intent {:intent/id :s11-process-intent
                :operation/id :s11-process-operation
                :generation/id :s11-process-g :activation/id :s11-process-a
                :grant/id :s11-process-grant :domain :production
                :adapter adapter-id :operation :process/start
                :idempotency-key "s11-process" :payload {}
                :recovery-policy :required :fence fence}
        dispatch (trusted-dispatcher runtime {adapter-id boundary}
                                             {[adapter-id :process/start]
                                              :recoverable})]
    (coordinator/submit-command! runtime
                                 {:command/type :grant/register :grant grant}
                                 "s11-process-grant")
    {:dispatch dispatch
     :receipt (lifecycle/start-process!
               runtime dispatch
               {:process/id process-id :generation/id :s11-process-g
                :activation/id :s11-process-a :lease-ids #{} :root-ids #{}}
               intent "s11-process")}))

(deftest process-start-receipt-is-consumed-once-across-process-and-lease
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        {:keys [dispatch receipt]}
        (start-s11-process! runtime build boundary :mock :s11-owner)
        operations @(:operations boundary)]
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :s11-alias :generation/id :s11-process-g
                        :activation/id :s11-process-a :lease-ids #{}
                        :root-ids #{}}}
     "s11-alias-register")
    (coordinator/submit-command!
     runtime {:command/type :process/change-status
              :process/id :s11-alias :status :starting}
     "s11-alias-starting")
    (let [offset (journal/last-offset journal)
          error (try
                  (coordinator/submit-command!
                   runtime {:command/type :process/change-status
                            :process/id :s11-alias :status :running
                            :start/receipt-id (:receipt/id receipt)}
                   "s11-alias-running")
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :process/start-provenance (:error/type (ex-data error))))
      (is (= offset (journal/last-offset journal)))
      (is (= operations @(:operations boundary))))
    (is (= :receipt/already-consumed
           (:error/type
            (ex-data
             (try
               (lifecycle/acquire-lease-from-receipt!
                runtime {:lease/id :s11-alias-lease}
                (:receipt/id receipt) "s11-alias-lease")
               (catch clojure.lang.ExceptionInfo e e))))))
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= {:owner/type :process :owner/id :s11-owner}
             (get-in state [:effect-receipt-owners (:receipt/id receipt)])))
      (is (= :running (get-in state [:processes :s11-owner :status])))
      (is (= :starting (get-in state [:processes :s11-alias :status])))
      (is (kernel/valid-state? state)))
    (lifecycle/stop-process! runtime dispatch :s11-owner "s11-owner-stop")
    (is (empty? @(:operations boundary)))))

(deftest process-start-receipt-and-owner-link-share-one-journal-batch
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        {:keys [receipt]}
        (start-s11-process! runtime build boundary :mock :s11-atomic)
        batch (some (fn [candidate]
                      (when (some #(and (= :receipt/recorded (:event/type %))
                                        (= (:receipt/id receipt)
                                           (get-in % [:receipt :receipt/id])))
                                  (:events candidate))
                        candidate))
                    (journal/read-batches journal 0 nil))
        types (mapv :event/type (:events batch))]
    (is (= [:receipt/recorded :effect-receipt/claimed
            :process/status-changed]
           (subvec types 0 3)))
    (is (= :running
           (get-in (coordinator/read-kernel-state runtime)
                   [:processes :s11-atomic :status])))
    (coordinator/close-coordinator! runtime)
    (let [fresh (coordinator/trusted-coordinator journal [catalog] bootstrap-secret)
          state (coordinator/read-kernel-state fresh)]
      (is (= :running (get-in state [:processes :s11-atomic :status])))
      (is (= {:owner/type :process :owner/id :s11-atomic}
             (get-in state [:effect-receipt-owners (:receipt/id receipt)])))
      (is (kernel/valid-state? state)))))

(deftest incomplete-process-start-prefixes-terminalize-after-restart
  (doseq [status [:planned :starting]]
    (let [{:keys [runtime build journal]} (fixture-runtime)]
      (stage-and-activate! runtime build :s11-process-g :s11-process-a)
      (coordinator/submit-command!
       runtime {:command/type :process/register
                :process {:process/id :s11-prefix
                          :generation/id :s11-process-g
                          :activation/id :s11-process-a
                          :lease-ids #{} :root-ids #{}}}
       (str "s11-prefix-register:" (name status)))
      (when (= :starting status)
        (coordinator/submit-command!
         runtime {:command/type :process/change-status
                  :process/id :s11-prefix :status :starting}
         "s11-prefix-starting"))
      (coordinator/close-coordinator! runtime)
      (let [fresh (coordinator/trusted-coordinator journal [catalog]
                                                   bootstrap-secret)
            report (supervisor/recover-runtime!
                    {:runtime fresh :bootstrap-secret bootstrap-secret
                     :adapters {} :policies {}})]
        (is (empty? (:errors report)))
        (is (= :failed
               (get-in (coordinator/read-kernel-state fresh)
                       [:processes :s11-prefix :status])))
        (is (kernel/valid-state? (coordinator/read-kernel-state fresh)))))))

(deftest inspection-restart-never-dispatches-business-effect
  (doseq [crash-point [:inspection/planned :intent/dispatched]]
    (let [{:keys [runtime build journal]} (fixture-runtime)
          calls (atom [])
          process-identity (atom nil)
          boundary
          (reify adapter/BoundaryAdapter
            (execute! [_ intent]
              (swap! calls conj [:execute (:intent/kind intent)])
              (let [identity (test-process-identity intent 111)]
                (reset! process-identity identity)
                (canonical/with-content-id
                 :receipt :receipt/id
                 {:result/version adapter/adapter-result-version
                  :result/type :execute
                  :subject/id (adapter/intent-subject-id intent)
                  :intent/id (:intent/id intent)
                  :operation/id (:operation/id intent)
                  :status :succeeded :external-ref "s11-inspection-process"
                  :result {:pid 111 :process/identity identity}
                  :recovery-token
                  {:recovery/id :s11-inspection-stop :recovery/type :release
                   :adapter :s11-inspection
                   :handler :process/terminate :handler/version 1
                   :catalog/id (:catalog/id intent) :fence (:fence intent)
                   :payload {:external-ref "s11-inspection-process"
                             :process/identity identity}}})))
            (reconcile! [_ intent]
              (swap! calls conj [:reconcile (:intent/kind intent)])
              (adapter/reconciliation-outcome intent :unknown))
            (recover! [_ token]
              (adapter/recovery-outcome token :recovered))
            (inspect! [_ ref]
              (swap! calls conj [:inspect ref])
              (adapter/inspection-outcome
               ref :present {:alive? true :external-ref ref :pid 111
                             :process/identity @process-identity})))
          {:keys [dispatch]}
          (start-s11-process! runtime build boundary :s11-inspection :s11-inspected)
          baseline @calls]
      (is (thrown? clojure.lang.ExceptionInfo
                   (binding [checkpoint/*checkpoint-hook*
                             (fn [point _]
                               (when (= crash-point point)
                                 (throw (ex-info "crash" {:error/type :test/crash}))))]
                     (dispatcher/inspect-external!
                      dispatch :process :s11-inspected))))
      (let [crashed-state (coordinator/read-kernel-state runtime)
            inspection (some #(when (= :entity/inspect (:intent/kind %)) %)
                             (vals (:intents crashed-state)))]
        (is (= (if (= :inspection/planned crash-point) :pending :dispatched)
               (:status inspection))))
      (coordinator/close-coordinator! runtime)
      (let [fresh (coordinator/trusted-coordinator journal [catalog]
                                                   bootstrap-secret)
            report (supervisor/recover-runtime!
                    {:runtime fresh :bootstrap-secret bootstrap-secret
                     :adapters {:s11-inspection boundary}
                     :policies {[:s11-inspection :process/start] :recoverable}})
            after (drop (count baseline) @calls)]
        (is (empty? (:errors report)))
        (is (seq after))
        (is (every? #(= :inspect (first %)) after))
        (is (every? #(not (contains? #{:execute :reconcile} (first %))) after))
        (is (kernel/valid-state? (coordinator/read-kernel-state fresh)))))))

(deftest inspection-rejects-hostile-entity-id-before-lookup
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        {:keys [dispatch]}
        (start-s11-process! runtime build boundary :mock :s11-hostile-owner)
        calls (atom 0)
        hostile (proxy [Object] []
                  (hashCode [] (swap! calls inc) 17)
                  (equals [_] (swap! calls inc) false))
        offset (journal/last-offset journal)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (dispatcher/inspect-external! dispatch :process hostile)))
    (is (zero? @calls))
    (is (= offset (journal/last-offset journal)))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest durable-scalars-have-identical-memory-file-admission
  (let [path (.toString (Files/createTempFile
                         "cordure-s11-scalars" ".edn"
                         (make-array FileAttribute 0)))
        memory-log (journal/memory-journal)
        file-log (journal/file-journal path)
        memory (coordinator/trusted-coordinator memory-log [catalog]
                                                bootstrap-secret)
        file (coordinator/trusted-coordinator file-log [catalog]
                                              bootstrap-secret)
        invalid [(float 0.1) Double/NaN Double/POSITIVE_INFINITY
                 Double/NEGATIVE_INFINITY]
        valid [true "text" \x :keyword 'symbol (byte 1) (short 2) (int 3)
               (long 4) 0.1 -0.0 (bigint 5) 6N 7M 8/9]]
    (doseq [[index value] (map-indexed vector invalid)]
      (doseq [[runtime log backend] [[memory memory-log :memory]
                                     [file file-log :file]]]
        (let [offset (journal/last-offset log)
              error (try
                      (coordinator/submit-command!
                       runtime {:command/type :audit/record
                                :record {:audit/type :s11/invalid-scalar
                                         :value value}}
                       (str "s11-invalid:" index ":" (name backend)))
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is error)
          (is (= offset (journal/last-offset log))))))
    (doseq [runtime [memory file]]
      (coordinator/submit-command!
       runtime {:command/type :audit/record
                :record {:audit/type :s11/valid-scalars :values valid}}
       "s11-valid"))
    (is (= (:kernel/root (coordinator/read-kernel-state memory))
           (:kernel/root (coordinator/read-kernel-state file))))
    (coordinator/close-coordinator! file)
    (let [fresh (coordinator/trusted-coordinator (journal/file-journal path)
                                                 [catalog] bootstrap-secret)]
      (is (= valid (get-in (coordinator/read-kernel-state fresh)
                           [:audit 0 :values])))
      (is (kernel/valid-state? (coordinator/read-kernel-state fresh))))))

(deftest adapter-exception-evidence-terminalizes-without-repeating-release
  (let [{:keys [runtime build journal]} (fixture-runtime)
        calls (atom 0)
        raw (reify adapter/BoundaryAdapter
              (execute! [_ _] nil)
              (reconcile! [_ _] nil)
              (recover! [_ _]
                (swap! calls inc)
                (throw (ex-info "hostile" {:error/type (Object.)})))
              (inspect! [_ external-ref]
                (adapter/inspection-outcome
                 external-ref :present {:present? true})))]
    (stage-and-activate! runtime build :s11-release-g :s11-release-a)
    (let [lease (acquire-physical-lease!
                 runtime build {:lease/id :s11-exception-release
                                :adapter :s11-release
                                :external-ref "s11-exception-release"
                                :recovery-key "s11-exception-release"})
          dispatch (trusted-dispatcher
                    runtime {:s11-release (adapter/production-adapter raw)} {})
          receipt (lifecycle/release-lease!
                   runtime dispatch :s11-exception-release
                   (:recovery-token lease) "s11-exception-release")
          intent-id (get-in (coordinator/read-kernel-state runtime)
                            [:leases :s11-exception-release :release-intent/id])]
      (is (= :failed (:status receipt)))
      (is (= {:error/type :adapter/exception :context :adapter/recover
              :message "Host boundary raised an exception"}
             (:error receipt)))
      (is (= receipt (dispatcher/dispatch-intent! dispatch intent-id)))
      (is (= 1 @calls))
      (is (= :release-failed
             (get-in (coordinator/read-kernel-state runtime)
                     [:leases :s11-exception-release :state])))
      (coordinator/close-coordinator! runtime)
      (let [fresh (coordinator/trusted-coordinator journal [catalog]
                                                   bootstrap-secret)
            report (supervisor/recover-runtime!
                    {:runtime fresh :bootstrap-secret bootstrap-secret
                     :adapters {:s11-release (adapter/production-adapter raw)}
                     :policies {}})]
        (is (empty? (:errors report)))
        (is (= 1 @calls))
        (is (kernel/valid-state? (coordinator/read-kernel-state fresh)))))))

(deftest managed-process-start-fresh-jvm-crash-prefixes-converge
  (let [manual-points #{:intent/dispatched :adapter/invoking :process/started}]
    (doseq [crash-point [:intent/dispatched :adapter/invoking :process/started
                         :process/marker-persisted :adapter/returned
                         :receipt/recorded :process/owner-linked]]
      (testing (str "managed Process start crash at " crash-point)
        (let [directory (.toFile (Files/createTempDirectory
                                  "cordure-managed-process-start"
                                  (make-array FileAttribute 0)))
              child (.start
                     (ProcessBuilder.
                      ^java.util.List
                      ["java" "-cp" (System/getProperty "java.class.path")
                       "clojure.main" "-m"
                       "ca.jhuo.cordure.fresh-jvm-workspace-crash"
                       (.getAbsolutePath directory) (subs (str crash-point) 1)
                       "managed-process"]))]
          (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
          (is (= 73 (.exitValue child)))
          (let [log (journal/file-journal
                     (str (java.io.File. directory "journal.edn")))
                fresh (trusted-replayed-runtime log)
                boundary (process-adapter/process-adapter
                          (str (java.io.File. directory "process-markers")))
                report (supervisor/recover-runtime!
                        {:runtime fresh :bootstrap-secret bootstrap-secret
                         :adapters {:process boundary}
                         :policies {[:process :process/start] :recoverable}})
                state (coordinator/read-kernel-state fresh)
                status (get-in state [:processes :fresh-managed-process :status])
                receipt (some #(when (= :fresh-intent (:intent/id %)) %)
                              (vals (:receipts state)))]
            (try
              (if (contains? manual-points crash-point)
                (do
                  (is (= :manual-reconciliation status))
                  (is (= :manual-reconciliation
                         (get-in state [:intents :fresh-intent :status])))
                  (is (some #(= :process-start (:kind %)) (:manual report))))
                (do
                  ;; Once the authenticated marker exists, the fresh Adapter
                  ;; must reconstruct the live OS identity instead of treating
                  ;; an empty in-memory handle table as absence.
                  (is (= :running status))
                  (is (:receipt/id receipt))
                  (is (= {:owner/type :process
                          :owner/id :fresh-managed-process}
                         (get-in state [:effect-receipt-owners
                                        (:receipt/id receipt)])))))
              (is (not (contains? #{:planned :starting} status)))
              (is (kernel/valid-state? state))
              (finally
                (if-let [token (:recovery-token receipt)]
                  (adapter/recover! boundary token)
                  (let [pid-file (java.io.File. directory "orphan-process.pid")]
                    (when (.exists pid-file)
                      (let [pid (Long/parseLong (.trim (slurp pid-file)))
                            handle (java.lang.ProcessHandle/of pid)]
                        (when (.isPresent handle)
                          (.destroyForcibly
                           ^java.lang.ProcessHandle (.get handle)))))))))))))))

(defspec durable-scalar-admission-equals-canonical-reader-fixed-point 100
  (prop/for-all
   [value (gen/elements
           [nil true false "" "e\u0301" \newline :plain :ns/value
            'plain 'ns/value (byte -1) (short 2) (int 3) (long 4)
            (java.math.BigInteger/valueOf 5) 6N 7M 8/9
            0.0 -0.0 Double/MIN_VALUE Double/MAX_VALUE
            (float 0.1) Float/NaN Float/POSITIVE_INFINITY
            Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY])]
   (let [round-trips?
         (try
           (let [decoded (edn/read-string (canonical/canonical-edn value))]
             (and (canonical/strict-edn-value? decoded) (= value decoded)))
           (catch Exception _ false))]
     (= (canonical/strict-edn-value? value) round-trips?))))

(deftest process-owner-admits-only-one-live-start-intent-before-effect
  (let [{:keys [runtime journal build]} (fixture-runtime)
        calls (atom 0)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ intent]
                     (swap! calls inc)
                     (let [identity (test-process-identity intent 120)]
                       (canonical/with-content-id
                        :receipt :receipt/id
                        {:result/version adapter/adapter-result-version
                         :result/type :execute
                         :subject/id (adapter/intent-subject-id intent)
                         :intent/id (:intent/id intent)
                         :operation/id (:operation/id intent)
                         :status :succeeded :external-ref "s12-owner"
                         :result {:pid 120 :process/identity identity}
                         :recovery-token
                         {:recovery/id :s12-owner-stop :recovery/type :release
                          :adapter :s12-owner
                          :handler :process/terminate :handler/version 1
                          :catalog/id (:catalog/id intent) :fence (:fence intent)
                          :payload {:external-ref "s12-owner"
                                    :process/identity identity}}})))
                   (reconcile! [_ intent]
                     (adapter/reconciliation-outcome intent :unknown))
                   (recover! [_ token]
                     (adapter/recovery-outcome token :recovered))
                   (inspect! [_ external-ref]
                     (adapter/inspection-outcome
                      external-ref :present {:alive? true})))]
    (stage-and-activate! runtime build :s12-owner-g :s12-owner-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :s12-owner-g :fence])
          grant {:grant/id :s12-owner-grant :generation/id :s12-owner-g
                 :activation/id :s12-owner-a :domain :production
                 :operations #{:process/start} :fence fence}
          base {:generation/id :s12-owner-g :activation/id :s12-owner-a
                :grant/id :s12-owner-grant :domain :production
                :adapter :s12-owner :operation :process/start :payload {}
                :recovery-policy :required :fence fence
                :effect/owner {:owner/type :process :owner/id :s12-owner-p}}
          first (assoc base :intent/id :s12-owner-i1
                       :operation/id :s12-owner-o1 :idempotency-key "s12-owner-1")
          second (assoc base :intent/id :s12-owner-i2
                        :operation/id :s12-owner-o2 :idempotency-key "s12-owner-2")]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "s12-owner-grant")
      (coordinator/submit-command!
       runtime {:command/type :process/register
                :process {:process/id :s12-owner-p :generation/id :s12-owner-g
                          :activation/id :s12-owner-a :lease-ids #{} :root-ids #{}}}
       "s12-owner-register")
      (coordinator/submit-command!
       runtime {:command/type :process/change-status :process/id :s12-owner-p
                :status :starting} "s12-owner-starting")
      (coordinator/submit-command! runtime {:command/type :intent/create :intent first}
                                   "s12-owner-first")
      (let [offset (journal/last-offset journal)
            error (try (coordinator/submit-command!
                        runtime {:command/type :intent/create :intent second}
                        "s12-owner-second")
                       nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :process/start-owner-preimage (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (zero? @calls)))
      (let [results (mapv deref
                          [(future
                             (try (coordinator/submit-command!
                                   runtime {:command/type :intent/create
                                            :intent second}
                                   "s12-owner-concurrent-2")
                                  :accepted
                                  (catch clojure.lang.ExceptionInfo e
                                    (:error/type (ex-data e)))))
                           (future
                             (try (coordinator/submit-command!
                                   runtime {:command/type :intent/create
                                            :intent (assoc second
                                                           :intent/id :s12-owner-i3
                                                           :operation/id :s12-owner-o3
                                                           :idempotency-key "s12-owner-3")}
                                   "s12-owner-concurrent-3")
                                  :accepted
                                  (catch clojure.lang.ExceptionInfo e
                                    (:error/type (ex-data e)))))] )]
        (is (= [:process/start-owner-preimage :process/start-owner-preimage]
               results))
        (is (zero? @calls)))
      (coordinator/close-coordinator! runtime)
      (let [fresh (coordinator/trusted-coordinator journal [catalog] bootstrap-secret)
            dispatch (trusted-dispatcher fresh {:s12-owner boundary}
                                           {[:s12-owner :process/start] :recoverable})]
        (is (thrown? clojure.lang.ExceptionInfo
                     (coordinator/submit-command!
                      fresh {:command/type :intent/create :intent second}
                      "s12-owner-second-restart")))
        (is (zero? @calls))
        (dispatcher/dispatch-intent! dispatch :s12-owner-i1)
        (is (= 1 @calls))
        (is (= :running (get-in (coordinator/read-kernel-state fresh)
                                [:processes :s12-owner-p :status])))
        (is (kernel/valid-state? (coordinator/read-kernel-state fresh)))))))

(deftest inspection-public-reconcile-and-terminal-redispatch-are-fenced
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom [])
        process-identity (atom nil)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ intent]
                     (swap! calls conj [:execute (:intent/kind intent)])
                     (let [identity (test-process-identity intent 121)]
                       (reset! process-identity identity)
                       (canonical/with-content-id
                        :receipt :receipt/id
                        {:result/version adapter/adapter-result-version
                         :result/type :execute
                         :subject/id (adapter/intent-subject-id intent)
                         :intent/id (:intent/id intent)
                         :operation/id (:operation/id intent)
                         :status :succeeded :external-ref "s12-inspection"
                         :result {:pid 121 :process/identity identity}
                         :recovery-token
                         {:recovery/id :s12-inspection-stop
                          :recovery/type :release
                          :adapter :s12-inspection
                          :handler :process/terminate :handler/version 1
                          :catalog/id (:catalog/id intent) :fence (:fence intent)
                          :payload {:external-ref "s12-inspection"
                                    :process/identity identity}}})))
                   (reconcile! [_ intent]
                     (swap! calls conj [:reconcile (:intent/kind intent)])
                     (adapter/reconciliation-outcome intent :unknown))
                   (recover! [_ token]
                     (adapter/recovery-outcome token :recovered))
                   (inspect! [_ ref]
                     (swap! calls conj [:inspect ref])
                     (adapter/inspection-outcome
                      ref :present {:external-ref ref :alive? true :pid 121
                                    :process/identity @process-identity})))
        {:keys [dispatch]} (start-s11-process! runtime build boundary
                                               :s12-inspection :s12-inspection-p)
        baseline (count @calls)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (binding [checkpoint/*checkpoint-hook*
                           (fn [point _]
                             (when (= :inspection/planned point)
                               (throw (ex-info "crash" {:error/type :test/crash}))))]
                   (dispatcher/inspect-external! dispatch :process
                                                 :s12-inspection-p))))
    (let [inspection (some #(when (= :entity/inspect (:intent/kind %)) %)
                           (vals (:intents (coordinator/read-kernel-state runtime))))]
      (dispatcher/reconcile-intent! dispatch (:intent/id inspection))
      (is (= [[:inspect "s12-inspection"]] (vec (drop baseline @calls))))
      (let [before (count @calls)]
        (is (= :succeeded
               (:status (dispatcher/dispatch-intent!
                         dispatch (:intent/id inspection)))))
        (is (= before (count @calls))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (binding [checkpoint/*checkpoint-hook*
                             (fn [point _]
                               (when (= :inspection/planned point)
                                 (throw (ex-info "crash" {:error/type :test/crash}))))]
                     (dispatcher/inspect-external! dispatch :process
                                                   :s12-inspection-p))))
      (let [pending (some #(when (and (= :entity/inspect (:intent/kind %))
                                      (= :pending (:status %))) %)
                          (vals (:intents (coordinator/read-kernel-state runtime))))
            before (count @calls)]
        (coordinator/submit-command!
         runtime {:command/type :generation/revoke :generation/id :s11-process-g
                  :reason :s12-test} "s12-inspection-revoke")
        (is (= :cancelled (get-in (coordinator/read-kernel-state runtime)
                                  [:intents (:intent/id pending) :status])))
        (is (= :dispatcher/intent-terminal
               (:error/type
                (ex-data (try (dispatcher/dispatch-intent!
                               dispatch (:intent/id pending))
                              nil (catch clojure.lang.ExceptionInfo e e))))))
        (is (= before (count @calls)))))))

(deftest malformed-adapter-results-terminalize-without-false-success-or-repeat
  (let [{:keys [runtime build]} (fixture-runtime)
        release-calls (atom 0)
        release-boundary (reify adapter/BoundaryAdapter
                           (execute! [_ _] nil) (reconcile! [_ _] nil)
                           (recover! [_ _] (swap! release-calls inc) nil)
                           (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s12-result-g :s12-result-a)
    (let [lease (acquire-physical-lease!
                 runtime build {:lease/id :s12-result-lease :adapter :s12-release
                                :external-ref "s12-still-present"
                                :recovery-key "s12-result-release"})
          dispatch (trusted-dispatcher
                    runtime {:s12-release (adapter/production-adapter
                                           release-boundary)} {})]
      (dotimes [_ 2]
        (is (thrown? clojure.lang.ExceptionInfo
                     (lifecycle/release-lease!
                      runtime dispatch :s12-result-lease (:recovery-token lease)
                      "s12-result-release"))))
      (let [state (coordinator/read-kernel-state runtime)]
        (is (= 1 @release-calls))
        (is (= :orphaned (get-in state [:leases :s12-result-lease :state])))
        (is (= :manual-reconciliation
               (get-in state [:intents
                              (get-in state [:leases :s12-result-lease
                                             :release-intent/id]) :status])))))
    (let [{runtime2 :runtime build2 :build journal2 :journal} (fixture-runtime)
          _ (stage-and-activate! runtime2 build2 :s12-ordinary-g :s12-ordinary-a)
          calls (atom 0)
          malformed (reify adapter/BoundaryAdapter
                      (execute! [_ _] (swap! calls inc) {:status :succeeded})
                      (reconcile! [_ _] {:reconciliation/status :not-executed})
                      (recover! [_ _] {:status :recovered})
                      (inspect! [_ _] nil))
          fence (get-in (coordinator/read-kernel-state runtime2)
                        [:generations :s12-ordinary-g :fence])
          grant {:grant/id :s12-result-grant :generation/id :s12-ordinary-g
                 :activation/id :s12-ordinary-a :domain :production
                 :operations #{:s12/effect} :fence fence}
          intent {:intent/id :s12-result-intent :operation/id :s12-result-op
                  :generation/id :s12-ordinary-g :activation/id :s12-ordinary-a
                  :grant/id :s12-result-grant :domain :production
                  :adapter :s12-malformed :operation :s12/effect
                  :idempotency-key "s12-result" :payload {}
                  :recovery-policy :none :fence fence}
          dispatch (trusted-dispatcher runtime2 {:s12-malformed malformed}
                                               {[:s12-malformed :s12/effect] :pure})]
      (coordinator/submit-command! runtime2 {:command/type :grant/register :grant grant}
                                   "s12-result-grant")
      (coordinator/submit-command! runtime2 {:command/type :intent/create :intent intent}
                                   "s12-result-intent")
      (dotimes [_ 2]
        (is (thrown? clojure.lang.ExceptionInfo
                     (dispatcher/dispatch-intent! dispatch :s12-result-intent))))
      (is (= 1 @calls))
      (is (= :manual-reconciliation
             (get-in (coordinator/read-kernel-state runtime2)
                     [:intents :s12-result-intent :status])))
      (is (kernel/valid-state? (coordinator/read-kernel-state runtime2)))
      (coordinator/close-coordinator! runtime2)
      (let [fresh (coordinator/trusted-coordinator journal2 [catalog]
                                                   bootstrap-secret)
            fresh-dispatch (trusted-dispatcher
                            fresh {:s12-malformed malformed}
                            {[:s12-malformed :s12/effect] :pure})]
        (is (thrown? clojure.lang.ExceptionInfo
                     (dispatcher/dispatch-intent! fresh-dispatch
                                                  :s12-result-intent)))
        (is (= 1 @calls))))))

(deftest closed-adapter-result-grammars-reject-durable-malformations
  (let [intent {:intent/id :s12-grammar-intent
                :operation/id :s12-grammar-operation}]
    (doseq [value [nil false {} {:status :succeeded}
                   {:intent/id :wrong :operation/id :s12-grammar-operation
                    :status :succeeded :receipt/id "wrong"}
                   {:intent/id :s12-grammar-intent :operation/id :wrong
                    :status :succeeded :receipt/id "wrong"}]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (adapter/assert-execute-result!
                    intent value :s12-execute-result))))
    (doseq [value [false {} {:reconciliation/status :applied}
                   {:reconciliation/status :invalid}]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (adapter/assert-reconciliation-result! intent value))))
    (doseq [value [nil false {} {:status :succeeded} {:status :invalid}]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (adapter/assert-recovery-result! value :s12-recovery-result))))
    (doseq [value [nil false {} {:inspection/status :present}
                   {:result/version 1 :inspection/status :present}
                   {:result/version 1 :inspection/status :invalid}]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (adapter/assert-inspection-result! value))))))

(deftest fresh-jvm-process-inspection-uses-persisted-process-identity
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-s12-process-marker"
                            (make-array FileAttribute 0)))
        marker-dir (str (java.io.File. directory "markers"))
        first (process-adapter/process-adapter marker-dir)
        intent {:intent/id :s12-os-intent :operation/id :s12-os-operation
                :idempotency-key "s12-os" :operation :process/start
                :payload {:command ["sh" "-c" "sleep 30"]}
                :catalog/id (:catalog/id catalog) :fence 1}
        receipt (adapter/execute! first intent)
        fresh (process-adapter/process-adapter marker-dir)
        observation (adapter/inspect! fresh (:external-ref receipt))]
    (try
      (is (= :present (:inspection/status observation)))
      (is (true? (get-in observation [:observation :value :alive?])))
      (is (= (get-in receipt [:result :process/identity :pid])
             (get-in observation [:observation :value :pid])))
      (finally
        (adapter/recover! fresh (:recovery-token receipt))))))

(deftest constructed-symbol-keyword-have-identical-memory-file-admission
  (let [path (.toString (Files/createTempFile
                         "cordure-s12-symbols" ".edn"
                         (make-array FileAttribute 0)))
        memory-log (journal/memory-journal)
        file-log (journal/file-journal path)
        memory (coordinator/trusted-coordinator memory-log [catalog] bootstrap-secret)
        file (coordinator/trusted-coordinator file-log [catalog] bootstrap-secret)
        values [(symbol "a b") (keyword "a b") (symbol "") (keyword "")
                (symbol "nil") (symbol "true") (symbol "1")
                (keyword "a\nb")]]
    (doseq [[index value] (map-indexed vector values)
            [runtime log backend] [[memory memory-log :memory]
                                   [file file-log :file]]]
      (let [offset (journal/last-offset log)
            error (try (coordinator/submit-command!
                        runtime {:command/type :audit/record
                                 :record {:audit/type :s12/symbol :value value}}
                        (str "s12-symbol-" index "-" (name backend)))
                       nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :kernel/raw-handle (:error/type (ex-data error))))
        (is (= offset (journal/last-offset log)))))))

(defspec arbitrary-symbol-keyword-admission-is-reader-fixed-point 100
  (prop/for-all
   [[kind namespace name]
    (gen/tuple (gen/elements [:symbol :keyword :namespaced-symbol
                              :namespaced-keyword])
               gen/string gen/string)]
   (let [value (try
                 (case kind
                   :symbol (symbol name)
                   :keyword (keyword name)
                   :namespaced-symbol (symbol namespace name)
                   :namespaced-keyword (keyword namespace name))
                 (catch Throwable _ ::constructor-rejected))]
     (if (= ::constructor-rejected value)
       true
       (let [fixed-point?
             (try
               (= value (edn/read-string (canonical/canonical-edn value)))
               (catch Exception _ false))]
         (= fixed-point? (canonical/strict-edn-value? value)))))))

(deftest effect-oracle-detects-process-and-receipt-owner-mutations
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        _ (start-s11-process! runtime build boundary :mock :s12-oracle-process)
        state (coordinator/read-kernel-state runtime)
        events (vec (mapcat :events
                            (journal/read-batches (:journal runtime) 0 nil)))
        expected (equivalence/kernel-effect-observable state)
        claim-index (first (keep-indexed
                            #(when (= :effect-receipt/claimed (:event/type %2)) %1)
                            events))
        process-index (first (keep-indexed
                              #(when (and (= :process/status-changed
                                             (:event/type %2))
                                          (= :running (:to %2))) %1)
                              events))
        without-claim (vec (concat (subvec events 0 claim-index)
                                   (subvec events (inc claim-index))))
        wrong-owner (assoc-in events [claim-index :owner :owner/id] :other)
        wrong-status (assoc-in events [process-index :to] :orphaned)]
    (is (= expected (equivalence/journal-effect-observable events)))
    (is (not= expected (equivalence/journal-effect-observable without-claim)))
    (is (not= expected (equivalence/journal-effect-observable wrong-owner)))
    (is (not= expected (equivalence/journal-effect-observable wrong-status)))))

(deftest recovery-publication-failure-uses-closed-manual-evidence-once
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil) (reconcile! [_ intent]
                                            (adapter/reconciliation-outcome
                                             intent :unknown))
                   (recover! [_ token]
                     (swap! calls inc)
                     (adapter/recovery-outcome token :recovered))
                   (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :s12-recovery-g :s12-recovery-a)
    (let [token (record-recovery-source! runtime :s12-recovery-g :s12-recovery-a
                                         :s12-recovery :s12-recovery-token {})
          plan (attach-test-process-parent!
                runtime {:recovery/id :s12-recovery-plan
                         :generation/id :s12-recovery-g
                         :activation/id :s12-recovery-a
                         :lease-ids #{:lease/shared}
                         :recovery/graph {:step #{}}} token)
          dispatch (trusted-dispatcher runtime {:s12-recovery boundary} {})]
      (is (thrown? clojure.lang.ExceptionInfo
                   (binding [checkpoint/*checkpoint-hook*
                             (fn [point data]
                               (when (and (= :command/validated point)
                                          (= :recovery/step-result
                                             (:command/type data)))
                                 (throw (ex-info "publication crash"
                                                 {:error/type :test/crash}))))]
                     (recovery/execute-recovery! runtime dispatch plan
                                                 {:step token}))))
      (let [state (coordinator/read-kernel-state runtime)]
        (is (= 1 @calls))
        (is (= :manual-reconciliation
               (get-in state [:recoveries :s12-recovery-plan :status])))
        (is (= :recovery/result-publication-failed
               (get-in state [:recoveries :s12-recovery-plan :manual :reason])))
        (is (empty? (get-in state [:recoveries :s12-recovery-plan
                                   :step-reservations]))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (recovery/execute-recovery! runtime dispatch plan {:step token})))
      (is (= 1 @calls))
      (is (kernel/valid-state? (coordinator/read-kernel-state runtime))))))

(deftest process-start-without-owner-is-rejected-before-effect
  (let [{:keys [runtime journal build]} (fixture-runtime)]
    (stage-and-activate! runtime build :s13-owner-g :s13-owner-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :s13-owner-g :fence])
          grant {:grant/id :s13-owner-grant :generation/id :s13-owner-g
                 :activation/id :s13-owner-a :domain :production
                 :operations #{:process/start} :fence fence}
          intent {:intent/id :s13-ownerless-intent
                  :operation/id :s13-ownerless-operation
                  :generation/id :s13-owner-g :activation/id :s13-owner-a
                  :grant/id :s13-owner-grant :domain :production
                  :adapter :s13-owner :operation :process/start
                  :idempotency-key "s13-ownerless" :payload {}
                  :recovery-policy :required :fence fence}]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "s13-owner-grant")
      (let [offset (journal/last-offset journal)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :intent/create :intent intent}
                     "s13-ownerless-intent")
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :process/start-owner-required
               (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (empty? (:processes (coordinator/read-kernel-state runtime))))
        (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))))

(deftest process-external-identity-does-not-alias-on-equal-operation-id
  (let [boundary (process-adapter/process-adapter)
        base {:operation/id :s13-shared-operation
              :operation :process/start
              :catalog/id (:catalog/id catalog) :fence 1
              :payload {:command ["sh" "-c" "sleep 30"]}}
        first-intent (assoc base :intent/id :s13-os-first
                           :idempotency-key "s13-os-first"
                           :effect/owner {:owner/type :process
                                          :owner/id :s13-os-first})
        second-intent (assoc base :intent/id :s13-os-second
                            :idempotency-key "s13-os-second"
                            :effect/owner {:owner/type :process
                                           :owner/id :s13-os-second})
        first-receipt (adapter/execute! boundary first-intent)
        second-receipt (adapter/execute! boundary second-intent)
        first-pid (get-in first-receipt [:result :pid])
        second-pid (get-in second-receipt [:result :pid])]
    (try
      (is (not= (:external-ref first-receipt)
                (:external-ref second-receipt)))
      (is (= :conflict
             (:recovery/status
              (adapter/recover!
               boundary
               (assoc-in (:recovery-token first-receipt)
                         [:payload :process/identity :effect/owner :owner/id]
                         :s13-os-second)))))
      (is (.isAlive (.get (java.lang.ProcessHandle/of (long first-pid)))))
      (is (.isAlive (.get (java.lang.ProcessHandle/of (long second-pid)))))
      (is (= :recovered
             (:recovery/status
              (adapter/recover! boundary (:recovery-token first-receipt)))))
      (is (not (.isPresent (java.lang.ProcessHandle/of (long first-pid)))))
      (is (.isAlive (.get (java.lang.ProcessHandle/of (long second-pid)))))
      (finally
        (adapter/recover! boundary (:recovery-token first-receipt))
        (adapter/recover! boundary (:recovery-token second-receipt))))))

(deftest stopping-one-process-never-terminates-another-process
  (let [boundary (process-adapter/process-adapter)
        make-intent (fn [id]
                      {:intent/id id :operation/id :s13-stop-shared
                       :operation :process/start
                       :idempotency-key (str "s13-stop-" (name id))
                       :effect/owner {:owner/type :process :owner/id id}
                       :catalog/id (:catalog/id catalog) :fence 1
                       :payload {:command ["sh" "-c" "sleep 30"]}})
        first (adapter/execute! boundary (make-intent :first))
        second (adapter/execute! boundary (make-intent :second))
        second-pid (get-in second [:result :pid])]
    (try
      (is (= :recovered
             (:recovery/status
              (adapter/recover! boundary (:recovery-token first)))))
      (is (.isAlive (.get (java.lang.ProcessHandle/of (long second-pid)))))
      (finally
        (adapter/recover! boundary (:recovery-token first))
        (adapter/recover! boundary (:recovery-token second))))))

(deftest namespaced-process-ids-have-distinct-stop-recoveries
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)]
    (stage-and-activate! runtime build :s13-rid-g :s13-rid-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :s13-rid-g :fence])
          grant {:grant/id :s13-rid-grant :generation/id :s13-rid-g
                 :activation/id :s13-rid-a :domain :production
                 :operations #{:process/start} :fence fence}
          dispatch (trusted-dispatcher runtime {:mock boundary}
                                               {[:mock :process/start]
                                                :recoverable})]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "s13-rid-grant")
      (doseq [[index process-id] (map-indexed vector
                                               [:alpha/worker :beta/worker])]
        (lifecycle/start-process!
         runtime dispatch
         {:process/id process-id :generation/id :s13-rid-g
          :activation/id :s13-rid-a :lease-ids #{} :root-ids #{}}
         {:intent/id [:s13-rid-intent index]
          :operation/id :s13-rid-shared-operation
          :generation/id :s13-rid-g :activation/id :s13-rid-a
          :grant/id :s13-rid-grant :domain :production
          :adapter :mock :operation :process/start
          :idempotency-key (str "s13-rid-" index) :payload {}
          :recovery-policy :required :fence fence}
         (str "s13-rid-start-" index)))
      (doseq [process-id [:alpha/worker :beta/worker]]
        (lifecycle/stop-process! runtime dispatch process-id
                                 (str "s13-rid-stop-" process-id)))
      (let [state (coordinator/read-kernel-state runtime)
            alpha-id (get-in state [:processes :alpha/worker :recovery/id])
            beta-id (get-in state [:processes :beta/worker :recovery/id])]
        (is (string? alpha-id))
        (is (not= alpha-id beta-id))
        (is (= {:parent/type :process :parent/id :alpha/worker}
               (get-in state [:recoveries alpha-id :parent])))
        (is (= {:parent/type :process :parent/id :beta/worker}
               (get-in state [:recoveries beta-id :parent])))
        (is (= #{:stopped}
               (set (map #(get-in state [:processes % :status])
                         [:alpha/worker :beta/worker]))))
        (is (kernel/valid-state? state))))))

(deftest existing-stop-recovery-must-match-process-parent-and-token
  (let [state (-> (kernel/initial-state)
                  (assoc-in [:processes :alpha]
                            {:process/id :alpha :recovery/id :shared})
                  (assoc-in [:recoveries :shared]
                            {:recovery/id :shared
                             :parent {:parent/type :process :parent/id :beta}}))
        errors (kernel/invariant-errors state)]
    (is (some #(and (= :process/stop-recovery-closure (:invariant %))
                    (= :alpha (:process/id %)))
              errors))
    (is (some #(= :recovery/process-parent-closure (:invariant %)) errors))))

(deftest contradictory-reconciliation-union-is-zero-retry-effect
  (let [{:keys [runtime build]} (fixture-runtime)
        _ (prepare-dispatched-effect-intent! runtime build)
        reconciles (atom 0)
        executes (atom 0)
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ _] (swap! executes inc) nil)
          (reconcile! [_ intent]
            (swap! reconciles inc)
            (assoc (adapter/reconciliation-outcome
                    intent :not-executed {:proof :absent})
                   :receipt {:contradiction true}))
          (recover! [_ token]
            (adapter/recovery-outcome token :recovered))
          (inspect! [_ external-ref]
            (adapter/inspection-outcome external-ref :absent)))
        dispatch (trusted-dispatcher
                  runtime {:s6 boundary} {[:s6 :s6/effect] :recoverable})]
    (is (thrown? clojure.lang.ExceptionInfo
                 (dispatcher/dispatch-intent! dispatch :s6-effect-intent)))
    (is (= 1 @reconciles))
    (is (zero? @executes))
    (is (= :manual-reconciliation
           (get-in (coordinator/read-kernel-state runtime)
                   [:intents :s6-effect-intent :status])))
    (is (thrown? clojure.lang.ExceptionInfo
                 (dispatcher/dispatch-intent! dispatch :s6-effect-intent)))
    (is (= 1 @reconciles))
    (is (zero? @executes))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest recovered-result-must-bind-requested-subject
  (let [requested {:recovery/id :requested :adapter :mock
                   :handler :mock/release :handler/version 1 :payload {}}
        different (assoc requested :recovery/id :different)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (adapter/assert-recovery-result!
                  requested (adapter/recovery-outcome different :recovered)
                  :s13-release-subject)))
    (is (= :recovered
           (:recovery/status
            (adapter/assert-recovery-result!
             requested (adapter/recovery-outcome requested :recovered)
             :s13-release-subject))))))

(deftest failed-conflict-unknown-recovery-results-never-complete
  (doseq [status [:failed :conflict :unknown]]
    (let [{:keys [runtime build]} (fixture-runtime)
          calls (atom 0)
          prefix (name status)
          generation-id (keyword (str "s13-" prefix "-g"))
          activation-id (keyword (str "s13-" prefix "-a"))
          recovery-id (keyword (str "s13-" prefix "-plan"))
          adapter-id (keyword (str "s13-" prefix))
          token-id (keyword (str "s13-" prefix "-token"))
          boundary (reify adapter/BoundaryAdapter
                     (execute! [_ _] nil)
                     (reconcile! [_ intent]
                       (adapter/reconciliation-outcome intent :unknown))
                     (recover! [_ token]
                       (swap! calls inc)
                       (adapter/recovery-outcome
                        token status {:reason :still-present}))
                     (inspect! [_ external-ref]
                       (adapter/inspection-outcome
                        external-ref :present {:present? true})))]
      (stage-and-activate! runtime build generation-id activation-id)
      (let [token (record-recovery-source!
                   runtime generation-id activation-id adapter-id token-id {})
            plan (attach-test-process-parent!
                  runtime {:recovery/id recovery-id
                           :generation/id generation-id
                           :activation/id activation-id
                           :lease-ids #{:lease/shared}
                           :recovery/graph {:step #{}}} token)
            dispatch (trusted-dispatcher runtime {adapter-id boundary} {})]
        (is (thrown? clojure.lang.ExceptionInfo
                     (recovery/execute-recovery! runtime dispatch plan
                                                 {:step token})))
        (let [state (coordinator/read-kernel-state runtime)]
          (is (= 1 @calls))
          (is (= :manual-reconciliation
                 (get-in state [:recoveries recovery-id :status])))
          (is (empty? (get-in state [:recoveries recovery-id
                                     :step-results])))
          (is (kernel/valid-state? state)))))))

(deftest utf8-byte-fixed-point-governs-all-durable-scalars
  (let [path (.toString (Files/createTempFile
                         "cordure-s13-utf8" ".edn"
                         (make-array FileAttribute 0)))
        memory-log (journal/memory-journal)
        file-log (journal/file-journal path)
        memory (coordinator/trusted-coordinator memory-log [catalog]
                                                bootstrap-secret)
        file (coordinator/trusted-coordinator file-log [catalog]
                                              bootstrap-secret)
        high (String. (char-array [(char 0xD800)]))
        low (String. (char-array [(char 0xDC00)]))
        pair (String. (Character/toChars 0x1F600))]
    (is (false? (canonical/strict-edn-value? high)))
    (is (false? (canonical/strict-edn-value? low)))
    (is (true? (canonical/strict-edn-value? pair)))
    (is (thrown? clojure.lang.ExceptionInfo (canonical/sha256 high)))
    (is (not= (canonical/sha256 pair) (canonical/sha256 "?")))
    (doseq [[index value] (map-indexed vector [high low])
            [runtime log backend] [[memory memory-log :memory]
                                   [file file-log :file]]]
      (let [offset (journal/last-offset log)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :audit/record
                              :record {:audit/type :s13/utf8 :value value}}
                     (str "s13-utf8-" index "-" (name backend)))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (= :kernel/raw-handle (:error/type (ex-data error))))
        (is (= offset (journal/last-offset log)))))))

(deftest unpaired-surrogates-do-not-collide-or-split-journals
  (let [high (String. (char-array [(char 0xD800)]))
        low (String. (char-array [(char 0xDC00)]))]
    (doseq [value [high low]]
      (is (false? (canonical/byte-fixed-point? value)))
      (is (thrown? clojure.lang.ExceptionInfo
                   (canonical/content-id :surrogate value))))
    (is (string? (canonical/content-id :unicode "?")))))

(deftest effect-oracle-folds-process-task-events
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :s13-task-g :s13-task-a)
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :s13-task-process
                        :generation/id :s13-task-g
                        :activation/id :s13-task-a
                        :lease-ids #{} :root-ids #{}}}
     "s13-task-register")
    (doseq [status [:starting :running]]
      (coordinator/submit-command!
       runtime {:command/type :process/change-status
                :process/id :s13-task-process :status status}
       (str "s13-task-" (name status))))
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin
              :process/id :s13-task-process :task/id :s13-task-complete}
     "s13-task-begin-complete")
    (let [events (vec (mapcat :events
                              (journal/read-batches (:journal runtime) 0 nil)))]
      (is (= (equivalence/kernel-effect-observable
              (coordinator/read-kernel-state runtime))
             (equivalence/journal-effect-observable events))))
    (coordinator/submit-command!
     runtime {:command/type :process/task-complete
              :process/id :s13-task-process :task/id :s13-task-complete
              :result {:value 1}}
     "s13-task-complete")
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin
              :process/id :s13-task-process :task/id :s13-task-cancel}
     "s13-task-begin-cancel")
    (coordinator/submit-command!
     runtime {:command/type :process/task-cancel
              :process/id :s13-task-process :task/id :s13-task-cancel
              :reason :shutdown}
     "s13-task-cancel")
    (let [state (coordinator/read-kernel-state runtime)
          events (vec (mapcat :events
                              (journal/read-batches (:journal runtime) 0 nil)))
          expected (equivalence/kernel-effect-observable state)
          complete-index (first
                          (keep-indexed
                           #(when (= :process/task-completed (:event/type %2)) %1)
                           events))
          cancel-index (first
                        (keep-indexed
                         #(when (= :process/task-cancelled (:event/type %2)) %1)
                         events))]
      (is (= expected (equivalence/journal-effect-observable events)))
      (is (not= expected
                (equivalence/journal-effect-observable
                 (assoc-in events [complete-index :result] {:value 2}))))
      (is (not= expected
                (equivalence/journal-effect-observable
                 (assoc-in events [cancel-index :reason] :different))))
      (is (kernel/valid-state? state)))))

(deftest postcommit-recovery-publication-does-not-manualize-success
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ intent]
                     (adapter/reconciliation-outcome intent :unknown))
                   (recover! [_ token]
                     (swap! calls inc)
                     (adapter/recovery-outcome token :recovered))
                   (inspect! [_ external-ref]
                     (adapter/inspection-outcome external-ref :absent)))]
    (stage-and-activate! runtime build :s13-post-g :s13-post-a)
    (let [token (record-recovery-source! runtime :s13-post-g :s13-post-a
                                         :s13-post :s13-post-token {})
          plan (attach-test-process-parent!
                runtime {:recovery/id :s13-post-plan
                         :generation/id :s13-post-g
                         :activation/id :s13-post-a
                         :lease-ids #{:lease/shared}
                         :recovery/graph {:step #{}}} token)
          dispatch (trusted-dispatcher runtime {:s13-post boundary} {})]
      (is (= :recovered
             (get-in
              (binding [checkpoint/*checkpoint-hook*
                        (fn [point data]
                          (when (and (= :kernel/state-published point)
                                     (= :recovery/step-result
                                        (:command/type data)))
                            (throw (ex-info "post commit"
                                            {:error/type :test/post-commit}))))]
                (recovery/execute-recovery! runtime dispatch plan {:step token}))
              [0 1 :recovery/status])))
      (let [state (coordinator/read-kernel-state runtime)]
        (is (= 1 @calls))
        (is (= :completed
               (get-in state [:recoveries :s13-post-plan :status])))
        (is (nil? (get-in state [:recoveries :s13-post-plan :manual])))
        (is (kernel/valid-state? state))))))

(deftest failed-process-receipt-with-external-ref-cannot-lose-owner-or-recovery
  (let [{:keys [runtime journal build]} (fixture-runtime)
        external (atom #{})
        recover-calls (atom 0)
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ intent]
            (let [external-ref "s14-partial-process"
                  identity (test-process-identity intent 141)
                  token {:recovery/id :s14-partial-token
                         :recovery/type :release
                         :adapter :s14-partial
                         :handler :process/terminate :handler/version 1
                         :catalog/id (:catalog/id intent) :fence (:fence intent)
                         :payload {:external-ref external-ref
                                   :process/identity identity}}]
              (swap! external conj external-ref)
              (canonical/with-content-id
               :receipt :receipt/id
               {:result/version adapter/adapter-result-version
                :result/type :execute
                :subject/id (adapter/intent-subject-id intent)
                :intent/id (:intent/id intent)
                :operation/id (:operation/id intent)
                :status :failed :effect/status :possibly-applied
                :error {:error/type :process/start-partial}
                :external-ref external-ref
                :result {:pid 141 :process/identity identity}
                :recovery-token token})))
          (reconcile! [_ intent]
            (adapter/reconciliation-outcome intent :unknown))
          (recover! [_ token]
            (swap! recover-calls inc)
            (swap! external disj (get-in token [:payload :external-ref]))
            (adapter/recovery-outcome token :recovered))
          (inspect! [_ external-ref]
            (adapter/inspection-outcome external-ref :absent)))
        _ (stage-and-activate! runtime build :s14-partial-g :s14-partial-a)
        fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations :s14-partial-g :fence])
        grant {:grant/id :s14-partial-grant :generation/id :s14-partial-g
               :activation/id :s14-partial-a :domain :production
               :operations #{:process/start} :fence fence}
        intent {:intent/id :s14-partial-intent
                :operation/id :s14-partial-operation
                :generation/id :s14-partial-g
                :activation/id :s14-partial-a
                :grant/id :s14-partial-grant :domain :production
                :adapter :s14-partial :operation :process/start
                :idempotency-key "s14-partial" :payload {}
                :recovery-policy :required :fence fence}
        dispatch (trusted-dispatcher
                  runtime {:s14-partial boundary}
                  {[:s14-partial :process/start] :recoverable})]
    (coordinator/submit-command! runtime
                                 {:command/type :grant/register :grant grant}
                                 "s14-partial-grant")
    (let [receipt (lifecycle/start-process!
                   runtime dispatch
                   {:process/id :s14-partial-process
                    :generation/id :s14-partial-g
                    :activation/id :s14-partial-a
                    :lease-ids #{} :root-ids #{}}
                   intent "s14-partial")
          fresh (trusted-replayed-runtime journal)
          replayed (coordinator/read-kernel-state fresh)
          external-before (set @external)
          report (supervisor/recover-runtime!
                  {:runtime fresh :bootstrap-secret bootstrap-secret
                   :adapters {:s14-partial boundary}
                   :policies {[:s14-partial :process/start] :recoverable}})
          state (coordinator/read-kernel-state fresh)]
      (is (= :failed (:status receipt)))
      (is (= :cleanup-required
             (get-in replayed [:processes :s14-partial-process :status])))
      (is (= "s14-partial-process"
             (get-in replayed [:processes :s14-partial-process :external-ref])))
      (is (= {:owner/type :process :owner/id :s14-partial-process}
             (get-in replayed [:effect-receipt-owners (:receipt/id receipt)])))
      (is (= (:recovery-token receipt)
             (get-in replayed [:processes :s14-partial-process
                               :start/provenance :recovery-token])))
      (is (= #{"s14-partial-process"} external-before))
      (is (empty? (:errors report)))
      (is (= :stopped
             (get-in state [:processes :s14-partial-process :status])))
      (is (= 1 @recover-calls))
      (is (empty? @external))
      (is (empty? (filter #(= :process (:kind %))
                          (progress/pending-obligations state))))
      (is (kernel/valid-state? (coordinator/read-kernel-state fresh))))))

(deftest failed-no-effect-execute-result-rejects-external-ref-and-result
  (let [intent {:intent/id :s14-no-effect-intent
                :operation/id :s14-no-effect-operation
                :generation/id :s14-g :activation/id :s14-a
                :domain :production :fence 1 :catalog/id (:catalog/id catalog)
                :adapter :mock :operation :mock/effect
                :idempotency-key "s14-no-effect"}
        base {:result/version adapter/adapter-result-version
              :result/type :execute
              :subject/id (adapter/intent-subject-id intent)
              :intent/id (:intent/id intent)
              :operation/id (:operation/id intent)
              :status :failed :effect/status :not-applied
              :error {:error/type :not-applied}}
        valid (canonical/with-content-id :receipt :receipt/id base)]
    (is (= :not-applied
           (:effect/status
            (adapter/assert-execute-result! intent valid :s14-no-effect))))
    (doseq [contradiction [(assoc base :external-ref "leaked")
                           (assoc base :result {:created true})]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (adapter/assert-execute-result!
                    intent
                    (canonical/with-content-id :receipt :receipt/id contradiction)
                    :s14-no-effect))))))

(deftest inspection-present-nil-cannot-orphan-a-live-process
  (let [{:keys [runtime build]} (fixture-runtime)
        delegate (process-adapter/process-adapter)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ intent]
                     (let [receipt (adapter/execute! delegate intent)]
                       (canonical/with-content-id
                        :receipt :receipt/id
                        (-> receipt
                            (dissoc :receipt/id)
                            (assoc-in [:recovery-token :adapter] :s14-nil)))))
                   (reconcile! [_ intent] (adapter/reconcile! delegate intent))
                   (recover! [_ token] (adapter/recover! delegate token))
                   (inspect! [_ external-ref]
                     {:result/version adapter/adapter-result-version
                      :result/type :inspection
                      :subject/id (adapter/inspection-subject-id external-ref)
                      :inspection/status :present
                      :observation nil}))
        _ (stage-and-activate! runtime build :s14-nil-g :s14-nil-a)
        fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations :s14-nil-g :fence])
        grant {:grant/id :s14-nil-grant :generation/id :s14-nil-g
               :activation/id :s14-nil-a :domain :production
               :operations #{:process/start} :fence fence}
        intent {:intent/id :s14-nil-intent :operation/id :s14-nil-operation
                :generation/id :s14-nil-g :activation/id :s14-nil-a
                :grant/id :s14-nil-grant :domain :production
                :adapter :s14-nil :operation :process/start
                :idempotency-key "s14-nil" :recovery-policy :required
                :payload {:command ["sh" "-c" "sleep 30"]} :fence fence}
        dispatch (trusted-dispatcher runtime {:s14-nil boundary}
                                             {[:s14-nil :process/start]
                                              :recoverable})]
    (coordinator/submit-command! runtime
                                 {:command/type :grant/register :grant grant}
                                 "s14-nil-grant")
    (let [receipt (lifecycle/start-process!
                   runtime dispatch
                   {:process/id :s14-nil-process :generation/id :s14-nil-g
                    :activation/id :s14-nil-a :lease-ids #{} :root-ids #{}}
                   intent "s14-nil")]
      (try
        (let [report (supervisor/recover-runtime!
                      {:runtime runtime :bootstrap-secret bootstrap-secret
                       :adapters {:s14-nil boundary}
                       :policies {[:s14-nil :process/start] :recoverable}})]
          (is (seq (:errors report)))
          (is (= :running
                 (get-in (coordinator/read-kernel-state runtime)
                         [:processes :s14-nil-process :status])))
          (is (kernel/valid-state? (coordinator/read-kernel-state runtime))))
        (finally
          (is (= :recovered
                 (:recovery/status
                  (adapter/recover! delegate (:recovery-token receipt))))))))))

(deftest supervisor-branches-on-inspection-status-not-observation-truthiness
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ intent]
                     (adapter/reconciliation-outcome intent :unknown))
                   (recover! [_ token]
                     (adapter/recovery-outcome token :recovered))
                   (inspect! [_ external-ref]
                     (adapter/inspection-outcome external-ref :present false)))
        _ (stage-and-activate! runtime build :s14-false-g :s14-false-a)
        lease (acquire-physical-lease!
               runtime build {:lease/id :s14-false-lease
                              :adapter :s14-false
                              :external-ref "s14-false-external"
                              :recovery-key "s14-false-release"})
        report (supervisor/recover-runtime!
                {:runtime runtime :bootstrap-secret bootstrap-secret
                 :adapters {:s14-false boundary} :policies {}})]
    (is (empty? (:errors report)))
    (is (= :ready (get-in (coordinator/read-kernel-state runtime)
                          [:leases :s14-false-lease :state])))
    (is (= false
           (get-in (dispatcher/inspect-external!
                    (trusted-dispatcher runtime {:s14-false boundary} {})
                    :lease :s14-false-lease)
                   [:observation :value])))
    (is (:recovery-token lease))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest legitimate-stale-process-marker-cannot-cross-owner-fence-or-generation
  (let [directory (.toString (Files/createTempDirectory
                              "cordure-s14-stale-marker"
                              (make-array FileAttribute 0)))
        first (process-adapter/process-adapter directory)
        old {:intent/id :s14-marker-intent :operation/id :s14-marker-operation
             :generation/id :s14-old-g :activation/id :s14-old-a
             :domain :production :fence 1 :catalog/id (:catalog/id catalog)
             :adapter :process :operation :process/start
             :idempotency-key "s14-marker"
             :effect/owner {:owner/type :process :owner/id :s14-old-process}
             :payload {:command ["sh" "-c" "sleep 30"]}}
        receipt (adapter/execute! first old)
        current (assoc old :generation/id :s14-new-g
                       :activation/id :s14-new-a :fence 2
                       :effect/owner {:owner/type :process
                                      :owner/id :s14-new-process})
        fresh (process-adapter/process-adapter directory)]
    (try
      (let [outcome (adapter/reconcile! fresh current)]
        (is (= :conflict (:reconciliation/status outcome)))
        (is (= :stale-process-subject
               (get-in outcome [:evidence :reason])))
        (is (nil? (:receipt outcome))))
      (finally
        (adapter/recover! fresh (:recovery-token receipt))))))

(deftest reconciled-process-receipt-is-bound-to-the-current-complete-subject
  (let [old {:intent/id :s14-inner-intent :operation/id :s14-inner-operation
             :generation/id :s14-old-g :activation/id :s14-old-a
             :domain :production :fence 1 :catalog/id (:catalog/id catalog)
             :adapter :process :operation :process/start
             :idempotency-key "s14-inner"
             :effect/owner {:owner/type :process :owner/id :s14-old}}
        current (assoc old :generation/id :s14-new-g :fence 2
                       :effect/owner {:owner/type :process :owner/id :s14-new})
        receipt (canonical/with-content-id
                 :receipt :receipt/id
                 {:result/version adapter/adapter-result-version
                  :result/type :execute
                  :subject/id (adapter/intent-subject-id old)
                  :intent/id (:intent/id old) :operation/id (:operation/id old)
                  :status :succeeded :external-ref "old"
                  :result {}})
        outcome (adapter/reconciliation-outcome current :applied receipt)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (adapter/assert-reconciliation-result! current outcome)))))

(defn- run-s14-late-cleanups [command-ids]
  (let [{:keys [runtime journal build]} (fixture-runtime)
        external (atom #{})
        calls (atom [])
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ intent]
                     (adapter/reconciliation-outcome intent :unknown))
                   (recover! [_ token]
                     (let [token-id (:recovery/id token)]
                       (swap! calls conj token-id)
                       (swap! external disj token-id)
                       (adapter/recovery-outcome token :recovered)))
                   (inspect! [_ external-ref]
                     (adapter/inspection-outcome external-ref :absent)))
        app-runtime (reducer/reducer-runtime (root/memory-root-store)
                                             (reducer/application-log))]
    (stage-and-activate! runtime build :s14-late-g :s14-late-a)
    (let [tokens (mapv (fn [index]
                         (record-recovery-source!
                          runtime :s14-late-g :s14-late-a :s14-late
                          (keyword (str "s14-late-token-" index)) {}))
                       (range (count command-ids)))
          dispatch (trusted-dispatcher runtime {:s14-late boundary} {})]
      (coordinator/submit-command! runtime
                                   {:command/type :run/begin
                                    :run/id :s14-late-run}
                                   "s14-late-run")
      (doseq [[index command-id token] (map vector (range) command-ids tokens)]
        (swap! external conj (:recovery/id token))
        (coordinator/submit-command!
         runtime {:command/type :command/issue :run/id :s14-late-run
                  :command {:command/id command-id
                            :intent/id [:recovery-source-intent
                                        (:recovery/id token)]
                            :lease-ids #{} :root-ids #{}}}
         (str "s14-late-command:"
              (canonical/content-id :command-request [index command-id])))
        (coordinator/submit-command!
         runtime {:command/type :command/complete
                  :command/id command-id :result {}}
         (str "s14-late-complete:"
              (canonical/content-id :command-request [index command-id]))))
      (coordinator/submit-command! runtime
                                   {:command/type :run/complete
                                    :run/id :s14-late-run}
                                   "s14-late-run-complete")
      (let [state (coordinator/read-kernel-state runtime)
            receipts (mapv (fn [token]
                             (some (fn [[_ receipt]]
                                     (when (= token (:recovery-token receipt))
                                       receipt))
                                   (:receipts state)))
                           tokens)
            results
            (mapv (fn [command-id receipt]
                    (application/deliver-command-result!
                     runtime app-runtime :unused :s14-late-run
                     {:command/id command-id :receipt receipt}
                     {} :schema/v1 0 dispatch))
                  command-ids receipts)
            final (coordinator/read-kernel-state runtime)]
        {:runtime runtime :journal journal :boundary boundary
         :app-runtime app-runtime :dispatch dispatch :receipts receipts
         :results results :calls-atom calls :calls @calls :external @external
         :recovery-ids (mapv #(get-in final [:commands % :late-recovery/id])
                             command-ids)
         :state final}))))

(deftest namespaced-late-command-ids-have-distinct-recovery-identities
  (let [ids [:alpha/work :beta/work "work" 7 [:work] {:id :work}]
        {:keys [recovery-ids state]} (run-s14-late-cleanups ids)]
    (is (= (count ids) (count (set recovery-ids))))
    (is (every? string? recovery-ids))
    (doseq [[command-id recovery-id] (map vector ids recovery-ids)]
      (is (= {:parent/type :late-command :parent/id command-id
              :run/id :s14-late-run}
             (get-in state [:recoveries recovery-id :parent]))))
    (is (kernel/valid-state? state))))

(deftest late-command-cleaned-requires-its-own-durable-completed-recovery
  (let [ids [:alpha/work :beta/work]
        {:keys [results calls external recovery-ids state]}
        (run-s14-late-cleanups ids)]
    (is (= [true true] (mapv :cleaned? results)))
    (is (= 2 (count calls)))
    (is (empty? external))
    (is (= #{:completed}
           (set (map #(get-in state [:recoveries % :status]) recovery-ids))))
    (is (kernel/valid-state? state))))

(defn- replace-utf8-replacement-with-invalid-byte [^bytes payload]
  (let [values (vec payload)
        index (first
               (keep-indexed
                (fn [index _value]
                  (when (= [(unchecked-byte 0xef)
                            (unchecked-byte 0xbf)
                            (unchecked-byte 0xbd)]
                           (subvec values index (min (count values)
                                                     (+ index 3))))
                    index))
                values))]
    (byte-array (concat (subvec values 0 index)
                        [(unchecked-byte 0x80)]
                        (subvec values (+ index 3))))))

(deftest file-journal-replay-rejects-valid-checksum-noncanonical-utf8-bytes
  (let [path (.toString (Files/createTempFile
                         "cordure-s14-frame" ".edn"
                         (make-array FileAttribute 0)))
        batch (journal/prepare-batch
               (let [append
                     (test-journal-batch
                      "s14-frame" 0
                      [{:event/id "s14-frame-event" :event/schema 1
                        :event/type :audit/recorded
                        :record {:audit/type :s14/frame :value "�"}}]
                      {:status :recorded})]
                 (assoc append :offset/from 0
                        :offset/to (count (:events append)))))
        malformed (replace-utf8-replacement-with-invalid-byte
                   (canonical/canonical-bytes batch))
        line (str (canonical/sha256-bytes malformed) " "
                  (.encodeToString (java.util.Base64/getEncoder) malformed)
                  "\n")]
    (Files/write (.toPath (java.io.File. path))
                 (.getBytes line java.nio.charset.StandardCharsets/US_ASCII)
                 (make-array java.nio.file.OpenOption 0))
    (let [loaded (journal/file-journal path)]
      (is (= 0 (journal/last-offset loaded)))
      (is (empty? (journal/read-batches loaded 0 nil)))
      (is (zero? (.length (java.io.File. path)))))))

(deftest checkpoint-replay-rejects-valid-semantic-hash-noncanonical-bytes
  (let [path (.toString (Files/createTempFile
                         "cordure-s14-checkpoint" ".edn"
                         (make-array FileAttribute 0)))
        semantic {:checkpoint/id :s14-checkpoint
                  :journal/offset 0 :value "�"}
        checkpoint (assoc semantic :checkpoint/hash
                          (canonical/sha256 semantic))
        malformed (replace-utf8-replacement-with-invalid-byte
                   (canonical/canonical-bytes checkpoint))]
    (Files/write (.toPath (java.io.File. path)) malformed
                 (make-array java.nio.file.OpenOption 0))
    (let [error (try (journal/read-checkpoint path) nil
                     (catch clojure.lang.ExceptionInfo e e))]
      (is (= :canonical/invalid-utf8 (:error/type (ex-data error)))))))

(deftest public-audit-cannot-forge-process-task-history
  (let [{:keys [runtime journal]} (fixture-runtime)
        offset (journal/last-offset journal)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :audit/record
                          :record {:audit/type :process/task-result
                                   :process/id :forged-process
                                   :task/id :forged-task
                                   :result {:forged true}}}
                 "s14-forged-task-audit")
                nil
                (catch clojure.lang.ExceptionInfo e e))]
    (is (= :audit/reserved-type (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (empty? (:process-task-history
                 (coordinator/read-kernel-state runtime))))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest completed-task-trace-without-begun-is-rejected-by-independent-fold
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :s14-task-g :s14-task-a)
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :s14-task-process
                        :generation/id :s14-task-g
                        :activation/id :s14-task-a
                        :lease-ids #{} :root-ids #{}}}
     "s14-task-register")
    (doseq [status [:starting :running]]
      (coordinator/submit-command!
       runtime {:command/type :process/change-status
                :process/id :s14-task-process :status status}
       (str "s14-task-" (name status))))
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin
              :process/id :s14-task-process :task/id :s14-task}
     "s14-task-begin")
    (coordinator/submit-command!
     runtime {:command/type :process/task-complete
              :process/id :s14-task-process :task/id :s14-task
              :result :done}
     "s14-task-complete")
    (let [events (vec (mapcat :events
                              (journal/read-batches (:journal runtime) 0 nil)))
          without-begun (filterv #(not= :process/task-begun
                                        (:event/type %))
                                 events)]
      (is (= (equivalence/kernel-effect-observable
              (coordinator/read-kernel-state runtime))
             (equivalence/journal-effect-observable events)))
      (is (thrown? clojure.lang.ExceptionInfo
                   (equivalence/journal-effect-observable without-begun))))))

(defn- hostile-recovery-run [throwable-fn]
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        boundary (reify adapter/BoundaryAdapter
                   (execute! [_ _] nil)
                   (reconcile! [_ intent]
                     (adapter/reconciliation-outcome intent :unknown))
                   (recover! [_ token]
                     (swap! calls inc)
                     (throwable-fn token))
                   (inspect! [_ external-ref]
                     (adapter/inspection-outcome external-ref :absent)))
        _ (stage-and-activate! runtime build :s14-throw-g :s14-throw-a)
        token (record-recovery-source! runtime :s14-throw-g :s14-throw-a
                                       :s14-throw :s14-throw-token {})
        plan (attach-test-process-parent!
              runtime {:recovery/id :s14-throw-plan
                       :generation/id :s14-throw-g
                       :activation/id :s14-throw-a
                       :lease-ids #{:lease/shared}
                       :recovery/graph {:step #{}}} token)
        dispatch (trusted-dispatcher runtime {:s14-throw boundary} {})]
    (doseq [_ (range 2)]
      (try (recovery/execute-recovery! runtime dispatch plan {:step token})
           (catch Throwable _ nil)))
    {:calls @calls :state (coordinator/read-kernel-state runtime)}))

(deftest recovery-assertion-error-consumes-reservation-before-retry
  (let [{:keys [calls state]}
        (hostile-recovery-run
         (fn [_] (throw (AssertionError. "hostile adapter"))))]
    (is (= 1 calls))
    (is (= :manual-reconciliation
           (get-in state [:recoveries :s14-throw-plan :status])))
    (is (= :recovery/hostile-throwable
           (get-in state [:recoveries :s14-throw-plan :manual :reason])))
    (is (empty? (get-in state [:recoveries :s14-throw-plan
                               :step-reservations])))
    (is (= 1 (get-in state [:recoveries :s14-throw-plan
                            :step-attempts :step])))
    (is (kernel/valid-state? state))))

(deftest hostile-throwable-cannot-repeat-recovery-effect-at-the-same-attempt
  (let [{:keys [calls state]}
        (hostile-recovery-run
         (fn [_] (throw (Error. "hostile result boundary"))))]
    (is (= 1 calls))
    (is (empty? (get-in state [:recoveries :s14-throw-plan
                               :step-results])))
    (is (empty? (get-in state [:recoveries :s14-throw-plan
                               :step-reservations])))
    (is (= :manual-reconciliation
           (get-in state [:recoveries :s14-throw-plan :status])))
    (is (kernel/valid-state? state))))

(deftest ordinary-possibly-applied-requires-durable-owner-or-is-rejected
  (let [{:keys [runtime build]} (fixture-runtime)
        _ (prepare-dispatched-effect-intent! runtime build)
        calls (atom 0)
        external (atom #{})
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ intent]
            (swap! calls inc)
            (swap! external conj "s15-ordinary-partial")
            (canonical/with-content-id
             :receipt :receipt/id
             {:result/version adapter/adapter-result-version
              :result/type :execute
              :subject/id (adapter/intent-subject-id intent)
              :intent/id (:intent/id intent)
              :operation/id (:operation/id intent)
              :status :failed :effect/status :possibly-applied
              :error {:error/type :partial}
              :external-ref "s15-ordinary-partial"
              :result {:written true}
              :recovery-token
              {:recovery/id :s15-ordinary-token :adapter :s6
               :handler :mock/release :handler/version 1
               :catalog/id (:catalog/id intent) :fence (:fence intent)
               :payload {:idempotency-key "s15-ordinary"}}}))
          (reconcile! [_ intent]
            (adapter/reconciliation-outcome intent :not-executed
                                            {:proof :absent}))
          (recover! [_ token] (adapter/recovery-outcome token :recovered))
          (inspect! [_ external-ref]
            (adapter/inspection-outcome external-ref :present true)))
        dispatch (trusted-dispatcher runtime {:s6 boundary}
                                             {[:s6 :s6/effect] :recoverable})]
    (is (thrown? clojure.lang.ExceptionInfo
                 (dispatcher/dispatch-intent! dispatch :s6-effect-intent)))
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= 1 @calls))
      (is (= #{"s15-ordinary-partial"} @external))
      (is (= :manual-reconciliation
             (get-in state [:intents :s6-effect-intent :status])))
      (is (nil? (some #(when (= :s6-effect-intent (:intent/id %)) %)
                      (vals (:receipts state)))))
      (is (empty? (:recoveries state)))
      (is (kernel/valid-state? state)))))

(defn- s15-invalid-process-receipt [mutate]
  (let [{:keys [runtime build]} (fixture-runtime)
        calls (atom 0)
        external (atom #{})
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ intent]
            (let [identity (test-process-identity intent 151)
                  external-ref "s15-real-process"
                  semantic
                  {:result/version adapter/adapter-result-version
                   :result/type :execute
                   :subject/id (adapter/intent-subject-id intent)
                   :intent/id (:intent/id intent)
                   :operation/id (:operation/id intent)
                   :status :failed :effect/status :possibly-applied
                   :error {:error/type :partial}
                   :external-ref external-ref
                   :result {:pid 151 :process/identity identity}
                   :recovery-token
                   {:recovery/id :s15-process-token :recovery/type :release
                    :adapter :s15-process
                    :handler :process/terminate :handler/version 1
                    :catalog/id (:catalog/id intent) :fence (:fence intent)
                    :payload {:external-ref external-ref
                              :process/identity identity}}}]
              (swap! external conj external-ref)
              (canonical/with-content-id :receipt :receipt/id
                                         (mutate semantic))))
          (reconcile! [_ intent]
            (adapter/reconciliation-outcome intent :unknown))
          (recover! [_ token]
            (swap! calls inc)
            (swap! external disj (get-in token [:payload :external-ref]))
            (adapter/recovery-outcome token :recovered))
          (inspect! [_ external-ref]
            (adapter/inspection-outcome external-ref :absent)))
        _ (stage-and-activate! runtime build :s15-subject-g :s15-subject-a)
        fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations :s15-subject-g :fence])
        grant {:grant/id :s15-subject-grant :generation/id :s15-subject-g
               :activation/id :s15-subject-a :domain :production
               :operations #{:process/start} :fence fence}
        intent {:intent/id :s15-subject-intent
                :operation/id :s15-subject-operation
                :generation/id :s15-subject-g :activation/id :s15-subject-a
                :grant/id :s15-subject-grant :domain :production
                :adapter :s15-process :operation :process/start
                :idempotency-key "s15-subject" :payload {}
                :recovery-policy :required :fence fence}
        dispatch (trusted-dispatcher runtime {:s15-process boundary}
                                             {[:s15-process :process/start]
                                              :recoverable})]
    (coordinator/submit-command! runtime
                                 {:command/type :grant/register :grant grant}
                                 "s15-subject-grant")
    (let [error (try
                  (lifecycle/start-process!
                   runtime dispatch
                   {:process/id :s15-subject-process
                    :generation/id :s15-subject-g
                    :activation/id :s15-subject-a
                    :lease-ids #{} :root-ids #{}}
                   intent "s15-subject")
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      {:error error :calls @calls :external @external
       :state (coordinator/read-kernel-state runtime)})))

(deftest process-partial-receipt-token-payload-must-name-recorded-external-ref
  (let [{:keys [error calls external state]}
        (s15-invalid-process-receipt
         #(assoc-in % [:recovery-token :payload :external-ref]
                    "s15-wrong-target"))]
    (is (= :dispatcher/invalid-adapter-result
           (:error/type (ex-data error))))
    (is (zero? calls))
    (is (= #{"s15-real-process"} external))
    (is (empty? (:effect-receipt-owners state)))
    (is (kernel/valid-state? state))))

(deftest process-token-identity-must-equal-result-and-marker-identity
  (let [{:keys [error calls state]}
        (s15-invalid-process-receipt
         #(assoc-in % [:recovery-token :payload :process/identity
                       :start-instant]
                    "wrong-start"))]
    (is (= :dispatcher/invalid-adapter-result
           (:error/type (ex-data error))))
    (is (zero? calls))
    (is (empty? (:receipts state)))
    (is (kernel/valid-state? state))))

(defn- s15-partial-process-fixture []
  (let [{:keys [runtime journal build]} (fixture-runtime)
        external (atom #{})
        calls (atom 0)
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ intent]
            (let [identity (test-process-identity intent 152)
                  external-ref "s15-cleanup-process"]
              (swap! external conj external-ref)
              (canonical/with-content-id
               :receipt :receipt/id
               {:result/version adapter/adapter-result-version
                :result/type :execute
                :subject/id (adapter/intent-subject-id intent)
                :intent/id (:intent/id intent)
                :operation/id (:operation/id intent)
                :status :failed :effect/status :possibly-applied
                :error {:error/type :partial}
                :external-ref external-ref
                :result {:pid 152 :process/identity identity}
                :recovery-token
                {:recovery/id :s15-cleanup-token :recovery/type :release
                 :adapter :s15-cleanup
                 :handler :process/terminate :handler/version 1
                 :catalog/id (:catalog/id intent) :fence (:fence intent)
                 :payload {:external-ref external-ref
                           :process/identity identity}}})))
          (reconcile! [_ intent]
            (adapter/reconciliation-outcome intent :unknown))
          (recover! [_ token]
            (swap! calls inc)
            (swap! external disj (get-in token [:payload :external-ref]))
            (adapter/recovery-outcome token :recovered))
          (inspect! [_ external-ref]
            (adapter/inspection-outcome external-ref :absent)))
        _ (stage-and-activate! runtime build :s15-cleanup-g :s15-cleanup-a)
        fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations :s15-cleanup-g :fence])
        grant {:grant/id :s15-cleanup-grant :generation/id :s15-cleanup-g
               :activation/id :s15-cleanup-a :domain :production
               :operations #{:process/start} :fence fence}
        intent {:intent/id :s15-cleanup-intent
                :operation/id :s15-cleanup-operation
                :generation/id :s15-cleanup-g :activation/id :s15-cleanup-a
                :grant/id :s15-cleanup-grant :domain :production
                :adapter :s15-cleanup :operation :process/start
                :idempotency-key "s15-cleanup" :payload {}
                :recovery-policy :required :fence fence}
        dispatch (trusted-dispatcher runtime {:s15-cleanup boundary}
                                             {[:s15-cleanup :process/start]
                                              :recoverable})]
    (coordinator/submit-command! runtime
                                 {:command/type :grant/register :grant grant}
                                 "s15-cleanup-grant")
    (lifecycle/start-process!
     runtime dispatch
     {:process/id :s15-cleanup-process :generation/id :s15-cleanup-g
      :activation/id :s15-cleanup-a :lease-ids #{} :root-ids #{}
      :deadline 1 :timeout-policy :manual-reconciliation}
     intent "s15-cleanup")
    {:runtime runtime :journal journal :boundary boundary :dispatch dispatch
     :external external :calls calls}))

(deftest ^{:mutation/cases
           {:process/table-key-substitution :invalid
            :process/planned-table-key-substitution :invalid
            :process/adapter-substitution :invalid
            :process/domain-substitution :invalid
            :process/fence-substitution :invalid
            :process/provenance-extension :valid}}
  process-provenance-binds-table-key-and-allows-schema3-extensions
  (let [{:keys [runtime]} (s15-partial-process-fixture)
        process-id :s15-cleanup-process
        state (coordinator/read-kernel-state runtime)
        provenance (get-in state [:processes process-id :start/provenance])
        readdress (fn [value]
                    (canonical/with-content-id
                     :process-start :process-start/id
                     (dissoc value :process-start/id)))
        extended (assoc-in state [:processes process-id :start/provenance]
                           (readdress (assoc provenance :schema3/extension true)))
        invalid
        {:process/table-key-substitution
         (-> state
             (assoc-in [:processes process-id :process/id] :forged-process)
             (assoc-in [:processes process-id :start/provenance]
                       (readdress (assoc provenance :process/id :forged-process))))
         :process/planned-table-key-substitution
         (assoc-in (kernel/initial-state) [:processes :planned-process]
                   {:process/id :forged-planned-process :status :planned})
         :process/adapter-substitution
         (assoc-in state [:processes process-id :adapter] :forged-adapter)
         :process/domain-substitution
         (assoc-in state [:processes process-id :domain] :forged-domain)
         :process/fence-substitution
         (update-in state [:processes process-id :fence] inc)}]
    (is (kernel/valid-state? state))
    (gate-evidence/mutation-case!
     :process/provenance-extension :valid
     (if (kernel/valid-state? extended) :valid :invalid))
    (doseq [[mutation-id mutated] invalid]
      (testing (name mutation-id)
        (gate-evidence/mutation-case!
         mutation-id :invalid
         (if (kernel/valid-state? mutated) :valid :invalid))))))

(deftest ^{:mutation/cases {:inspection/payload-extension :valid}}
  process-inspection-subject-allows-schema3-payload-extensions
  (let [{:keys [runtime dispatch external]} (s15-partial-process-fixture)
        _ (reset! external #{})
        _ (dispatcher/inspect-external! dispatch :process :s15-cleanup-process)
        state (coordinator/read-kernel-state runtime)
        intent-id (some (fn [[id intent]]
                          (when (= :entity/inspect (:intent/kind intent)) id))
                        (:intents state))
        extended (assoc-in state [:intents intent-id :payload :schema3/extension]
                           true)]
    (is (kernel/valid-state? state))
    (gate-evidence/mutation-case!
     :inspection/payload-extension :valid
     (if (kernel/valid-state? extended) :valid :invalid))))

(deftest cleanup-required-orphan-cannot-be-quiescent-or-release-borrower
  (let [{:keys [runtime dispatch external]} (s15-partial-process-fixture)
        state (coordinator/read-kernel-state runtime)]
    (is (= :cleanup-required
           (get-in state [:processes :s15-cleanup-process :status])))
    (is (= :live
           (get-in state [:borrowers [:process :s15-cleanup-process] :status])))
    (is (= #{"s15-cleanup-process"} @external))
    (is (some #(and (= :process (:kind %))
                    (= :s15-cleanup-process (:id %)))
              (progress/pending-obligations state)))
    (is (false? (progress/quiescent? state)))
    (lifecycle/stop-process! runtime dispatch :s15-cleanup-process
                             "s15-cleanup-test-hygiene")))

(deftest supervisor-recovers-partial-process-or-durably-manualizes
  (let [{:keys [journal boundary external calls]}
        (s15-partial-process-fixture)
        fresh (trusted-replayed-runtime journal)
        report (supervisor/recover-runtime!
                {:runtime fresh :bootstrap-secret bootstrap-secret
                 :adapters {:s15-cleanup boundary}
                 :policies {[:s15-cleanup :process/start] :recoverable}})
        state (coordinator/read-kernel-state fresh)]
    (is (empty? (:errors report)))
    (is (= 1 @calls))
    (is (empty? @external))
    (is (= :stopped
           (get-in state [:processes :s15-cleanup-process :status])))
    (is (= :completed
           (get-in state [:recoveries
                          (get-in state [:processes :s15-cleanup-process
                                         :recovery/id])
                          :status])))
    (is (kernel/valid-state? state))))

(deftest late-recovery-id-is-a-fixed-point-of-durable-authoritative-preimage
  (let [{:keys [recovery-ids state]} (run-s14-late-cleanups [:s15/fixed])
        recovery-id (first recovery-ids)
        recovery (get-in state [:recoveries recovery-id])
        preimage (:recovery/identity-preimage recovery)]
    (is (map? preimage))
    (is (= recovery-id
           (canonical/content-id :late-command-recovery preimage)))
    (is (not= (:recovery/tokens preimage) (:recovery/tokens recovery)))
    (is (= (:parent preimage) (:parent recovery)))
    (is (kernel/valid-state? state))))

(deftest duplicate-late-result-is-idempotent-before-and-after-restart
  (let [command-id :s15/duplicate
        {:keys [runtime journal boundary app-runtime dispatch receipts
                calls-atom recovery-ids]}
        (run-s14-late-cleanups [command-id])
        command-result {:command/id command-id :receipt (first receipts)}
        offset (journal/last-offset journal)
        duplicate
        (application/deliver-command-result!
         runtime app-runtime :unused :s14-late-run command-result
         {} :schema/v1 0 dispatch)
        fresh (trusted-replayed-runtime journal)
        fresh-dispatch (trusted-dispatcher fresh {:s14-late boundary} {})
        restarted
        (application/deliver-command-result!
         fresh app-runtime :unused :s14-late-run command-result
         {} :schema/v1 0 fresh-dispatch)
        state (coordinator/read-kernel-state fresh)]
    (is (true? (:cleaned? duplicate)))
    (is (true? (:cleaned? restarted)))
    (is (= 1 (count @calls-atom)))
    (is (= offset (journal/last-offset journal)))
    (is (= :completed
           (get-in state [:recoveries (first recovery-ids) :status])))
    (is (kernel/valid-state? state))))

(defn- s15-running-logical-process []
  (let [{:keys [runtime journal build]} (fixture-runtime)
        generation-id :s15-task-g
        activation-id :s15-task-a
        process-id :s15-task-process]
    (stage-and-activate! runtime build generation-id activation-id)
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id process-id :generation/id generation-id
                        :activation/id activation-id
                        :lease-ids #{} :root-ids #{}}}
     "s15-task-register")
    (doseq [status [:starting :running]]
      (coordinator/submit-command!
       runtime {:command/type :process/change-status
                :process/id process-id :status status}
       (str "s15-task-" (name status))))
    {:runtime runtime :journal journal :build build :process-id process-id}))

(deftest duplicate-process-task-begin-is-rejected-before-append
  (let [{:keys [runtime journal process-id]} (s15-running-logical-process)]
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin
              :process/id process-id :task/id :same-task}
     "s15-task-first")
    (let [offset (journal/last-offset journal)
          error (try
                  (coordinator/submit-command!
                   runtime {:command/type :process/task-begin
                            :process/id process-id :task/id :same-task}
                   "s15-task-duplicate")
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      (is (= :process/task-duplicate (:error/type (ex-data error))))
      (is (= offset (journal/last-offset journal)))
      (is (= #{:same-task}
             (get-in (coordinator/read-kernel-state runtime)
                     [:processes process-id :in-flight])))
      (is (= (equivalence/kernel-effect-observable
              (coordinator/read-kernel-state runtime))
             (equivalence/journal-effect-observable
              (vec (mapcat :events (journal/read-batches journal 0 nil)))))))))

(deftest nil-process-task-id-is-rejected-before-state-lookup-or-hash
  (let [{:keys [runtime journal]} (fixture-runtime)
        offset (journal/last-offset journal)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :process/task-begin
                          :process/id :does-not-exist :task/id nil}
                 "s15-nil-task")
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :process/task-id-required (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (empty? (:process-task-history
                 (coordinator/read-kernel-state runtime))))))

(deftest failed-stop-with-in-flight-task-does-not-leave-an-unrecoverable-prefix
  (let [{:keys [runtime journal process-id]} (s15-running-logical-process)
        dispatch (trusted-dispatcher runtime {} {})]
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin
              :process/id process-id :task/id :active-task}
     "s15-stop-task")
    (let [offset (journal/last-offset journal)
          error (try
                  (lifecycle/stop-process! runtime dispatch process-id
                                           "s15-stop-rejected")
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      (is (= :process/in-flight (:error/type (ex-data error))))
      (is (= offset (journal/last-offset journal)))
      (is (= :running
             (get-in (coordinator/read-kernel-state runtime)
                     [:processes process-id :status]))))
    (coordinator/submit-command!
     runtime {:command/type :process/task-cancel
              :process/id process-id :task/id :active-task
              :reason :shutdown}
     "s15-stop-cancel")
    (lifecycle/stop-process! runtime dispatch process-id "s15-stop-clean")
    (is (= :stopped
           (get-in (coordinator/read-kernel-state runtime)
                   [:processes process-id :status])))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(defn- s15-stored-batch
  ([request-key from events]
   (s15-stored-batch request-key from nil events))
  ([request-key from to events]
   (let [reply {:status :recorded}
         events (mapv #(dissoc % :event/id :event/schema) events)
         command (if (and (= 1 (count events))
                          (= :audit/recorded (:event/type (first events))))
                   {:command/type :audit/record
                    :record (:record (first events))}
                   {:command/type :test/unproducible})
         request-body {:event/type :request/committed
                       :request-key request-key :reply reply
                       :command command}
         bodies (conj events request-body)
         events (mapv (fn [index body]
                        (assoc body :event/id
                               (canonical/content-id
                                :event {:request-key request-key
                                        :index index :event body})
                               :event/schema 1))
                      (range) bodies)
         to (or to (+ from (count events)))
         semantic {:journal/format-version journal/journal-format-version
                   :batch/id (journal/batch-id request-key events)
                   :request-key request-key :expected-offset from
                   :events events :reply reply
                   :offset/from from :offset/to to}]
     (assoc semantic :batch/hash (canonical/sha256 semantic)))))

(defn- s15-write-frames! [path batches]
  (let [lines
        (apply str
               (for [batch batches
                     :let [payload (canonical/canonical-bytes batch)]]
                 (str (canonical/sha256-bytes payload) " "
                      (.encodeToString (java.util.Base64/getEncoder) payload)
                      "\n")))]
    (Files/write (.toPath (java.io.File. path))
                 (.getBytes lines java.nio.charset.StandardCharsets/US_ASCII)
                 (make-array java.nio.file.OpenOption 0))))

(defn- s15-event [id]
  {:event/id id :event/schema 1 :event/type :audit/recorded
   :record {:audit/type :s15/journal :id id}})

(deftest file-journal-rejects-offset-event-count-mismatch
  (let [path (.toString (Files/createTempFile
                         "cordure-s15-offset" ".edn"
                         (make-array FileAttribute 0)))
        impossible (s15-stored-batch "s15-offset" 0 999 [])]
    (s15-write-frames! path [impossible])
    (let [loaded (journal/file-journal path)]
      (is (zero? (journal/last-offset loaded)))
      (is (empty? (journal/read-batches loaded 0 nil)))
      (is (zero? (.length (java.io.File. path)))))))

(deftest file-journal-rejects-duplicate-request-key-across-frames
  (let [path (.toString (Files/createTempFile
                         "cordure-s15-request" ".edn"
                         (make-array FileAttribute 0)))
        first-batch (s15-stored-batch "same-request" 0
                                      [(s15-event :s15-request-a)])
        second-batch (s15-stored-batch "same-request" 2
                                       [(s15-event :s15-request-b)])]
    (s15-write-frames! path [first-batch second-batch])
    (let [loaded (journal/file-journal path)]
      (is (= 2 (journal/last-offset loaded)))
      (is (= [first-batch] (journal/read-batches loaded 0 nil)))
      (is (= first-batch
             (journal/batch-by-request loaded "same-request"))))))

(deftest file-journal-derives-event-occurrence-id-from-request-and-index
  (let [within-path (.toString (Files/createTempFile
                                "cordure-s15-event-within" ".edn"
                                (make-array FileAttribute 0)))
        across-path (.toString (Files/createTempFile
                                "cordure-s15-event-across" ".edn"
                                (make-array FileAttribute 0)))
        event (s15-event :s15-duplicate-event)
        within (s15-stored-batch "within" 0 [event event])
        first-batch (s15-stored-batch "first" 0 [event])
        second-batch (s15-stored-batch "second" 2 [event])]
    (s15-write-frames! within-path [within])
    (s15-write-frames! across-path [first-batch second-batch])
    (let [loaded (journal/file-journal within-path)
          ids (mapv :event/id (:events within))]
      (is (= 3 (journal/last-offset loaded)))
      (is (= (count ids) (count (set ids)))))
    (let [loaded (journal/file-journal across-path)
          batches (journal/read-batches loaded 0 nil)
          ids (mapv :event/id (mapcat :events batches))]
      (is (= 4 (journal/last-offset loaded)))
      (is (= [first-batch second-batch] batches))
      (is (= (count ids) (count (set ids)))))))

(deftest memory-file-restart-and-compaction-share-batch-admission-semantics
  (let [path (.toString (Files/createTempFile
                         "cordure-s15-differential" ".edn"
                         (make-array FileAttribute 0)))
        memory (journal/memory-journal)
        file (journal/file-journal path)
        events [(s15-event :s15-differential)]
        batch (test-journal-batch "s15-differential" 0 events
                                  {:status :recorded})]
    (doseq [backend [memory file]]
      (is (= :appended (:status (journal/append-batch! backend batch))))
      (is (= :duplicate (:status (journal/append-batch! backend batch)))))
    (let [restarted (journal/file-journal path)]
      (is (= (journal/read-batches memory 0 nil)
             (journal/read-batches restarted 0 nil)))
      (is (= (journal/last-offset memory) (journal/last-offset restarted))))
    (doseq [backend [memory file]]
      (let [bad (assoc batch :request-key "other-request"
                       :expected-offset 1)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (journal/append-batch! backend bad)))))
    (is (= 0 (:removed
              (journal/compact-file-journal! file 1 (constantly false)))))
    (is (= (journal/read-batches memory 0 nil)
           (journal/read-batches (journal/file-journal path) 0 nil)))))

;; Round 16: authority, liveness, temporal identity, and Journal semantic
;; admission must close at the first durable boundary.

(deftest cleanup-required-orphan-requires-current-trusted-absent-inspection
  (let [{:keys [runtime dispatch external]} (s15-partial-process-fixture)]
    ;; The mock inspection is truthful only after the simulated object is gone.
    (reset! external #{})
    (is (= :absent
           (:inspection/status
            (dispatcher/inspect-external!
             dispatch :process :s15-cleanup-process))))
    (let [state (coordinator/read-kernel-state runtime)
          process (get-in state [:processes :s15-cleanup-process])
          receipt-id (:orphan/inspection-receipt-id process)
          receipt (get-in state [:receipts receipt-id])]
      (is (= :orphaned (:status process)))
      (is (contains? (:trusted-receipt-ids state) receipt-id))
      (is (= :absent (get-in receipt [:result :inspection/status])))
      (is (= :released
             (get-in state [:borrowers [:process :s15-cleanup-process]
                            :status])))
      (is (progress/quiescent? state))
      (is (kernel/valid-state? state)))))

(deftest public-process-orphan-is-zero-event-rejected
  (let [{:keys [runtime journal external dispatch]}
        (s15-partial-process-fixture)
        offset (journal/last-offset journal)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :process/change-status
                          :process/id :s15-cleanup-process
                          :status :orphaned}
                 "s16-public-orphan")
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :process/orphan-inspection-required
           (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (= :cleanup-required
           (get-in (coordinator/read-kernel-state runtime)
                   [:processes :s15-cleanup-process :status])))
    (is (= #{"s15-cleanup-process"} @external))
    (lifecycle/stop-process! runtime dispatch :s15-cleanup-process
                             "s16-public-orphan-hygiene")))

(defn- s16-late-command-fixture
  ([] (s16-late-command-fixture true))
  ([close-run?]
  (let [{:keys [runtime journal build]} (fixture-runtime)
        external (atom #{})
        calls (atom [])
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ _] nil)
          (reconcile! [_ intent]
            (adapter/reconciliation-outcome intent :unknown))
          (recover! [_ token]
            (swap! calls conj (:recovery/id token))
            (swap! external disj (:recovery/id token))
            (adapter/recovery-outcome token :recovered))
          (inspect! [_ external-ref]
            (adapter/inspection-outcome external-ref :absent)))
        app-runtime (reducer/reducer-runtime (root/memory-root-store)
                                             (reducer/application-log))]
    (stage-and-activate! runtime build :s16-late-g :s16-late-a)
    (let [token (record-recovery-source!
                 runtime :s16-late-g :s16-late-a :s16-late
                 :s16-late-token {})
          dispatch (trusted-dispatcher runtime {:s16-late boundary} {})]
      (swap! external conj (:recovery/id token))
      (coordinator/submit-command!
       runtime {:command/type :run/begin :run/id :s16-late-run}
       "s16-late-run")
      (coordinator/submit-command!
       runtime {:command/type :command/issue :run/id :s16-late-run
                :command {:command/id :s16-late-command
                          :intent/id [:recovery-source-intent
                                      (:recovery/id token)]
                          :lease-ids #{} :root-ids #{}}}
       "s16-late-command")
      (coordinator/submit-command!
       runtime {:command/type :command/complete
                :command/id :s16-late-command :result {}}
       "s16-late-command-complete")
      (when close-run?
        (coordinator/submit-command!
         runtime {:command/type :run/complete :run/id :s16-late-run}
         "s16-late-run-complete"))
      (let [state (coordinator/read-kernel-state runtime)
            receipt (some (fn [[_ candidate]]
                            (when (= token (:recovery-token candidate))
                              candidate))
                          (:receipts state))]
        {:runtime runtime :journal journal :external external :calls calls
         :boundary boundary :app-runtime app-runtime :dispatch dispatch
         :receipt receipt :token token})))))

(deftest late-result-missing-token-cannot-suppress-durable-cleanup
  (let [{:keys [runtime journal external calls app-runtime dispatch receipt]}
        (s16-late-command-fixture)
        offset (journal/last-offset journal)
        altered (dissoc receipt :recovery-token)
        error (try
                (application/deliver-command-result!
                 runtime app-runtime :unused :s16-late-run
                 {:command/id :s16-late-command :receipt altered}
                 {} :schema/v1 0 dispatch)
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :command/receipt-mismatch (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (empty? @calls))
    (let [result (application/deliver-command-result!
                  runtime app-runtime :unused :s16-late-run
                  {:command/id :s16-late-command}
                  {} :schema/v1 0 dispatch)
          state (coordinator/read-kernel-state runtime)
          recovery-id (get-in state [:commands :s16-late-command
                                     :late-recovery/id])]
      (is (true? (:cleaned? result)))
      (is (empty? @external))
      (is (= [:s16-late-token] @calls))
      (is (= :completed (get-in state [:recoveries recovery-id :status])))
      (is (kernel/valid-state? state)))))

(deftest late-result-receipt-must-equal-trusted-command-receipt
  (let [{:keys [runtime journal external calls app-runtime dispatch receipt]}
        (s16-late-command-fixture)
        offset (journal/last-offset journal)
        forged (assoc receipt :external-ref "different-object")
        error (try
                (application/deliver-command-result!
                 runtime app-runtime :unused :s16-late-run
                 {:command/id :s16-late-command :receipt forged}
                 {} :schema/v1 0 dispatch)
                nil
                (catch clojure.lang.ExceptionInfo error error))
        state (coordinator/read-kernel-state runtime)]
    (is (= :command/receipt-mismatch (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (= #{:s16-late-token} @external))
    (is (empty? @calls))
    (is (nil? (get-in state [:commands :s16-late-command
                             :late-recovery/id])))
    (is (kernel/valid-state? state))))

(deftest process-token-outer-authority-is-exact-at-receipt-admission
  (let [{:keys [error calls external state]}
        (s15-invalid-process-receipt
         #(assoc-in % [:recovery-token :fence] 999999))]
    (is (= :dispatcher/invalid-adapter-result
           (:error/type (ex-data error))))
    (is (zero? calls))
    (is (= #{"s15-real-process"} external))
    (is (empty? (:trusted-receipt-ids state)))
    (is (empty? (:recoveries state)))
    (is (not= :cleanup-required
              (get-in state [:processes :s15-subject-process :status])))
    (is (kernel/valid-state? state))))

(deftest cleanup-preplan-failure-durably-manualizes
  (let [{:keys [journal external calls]} (s15-partial-process-fixture)
        fresh (trusted-replayed-runtime journal)
        report (supervisor/recover-runtime!
                {:runtime fresh :bootstrap-secret bootstrap-secret
                 :adapters {} :policies {}})
        state (coordinator/read-kernel-state fresh)]
    (is (empty? (:errors report)))
    (is (some #(and (= :process-cleanup (:kind %))
                    (= :s15-cleanup-process (:id %)))
              (:manual report)))
    (is (= :manual-reconciliation
           (get-in state [:processes :s15-cleanup-process :status])))
    (is (= :released
           (get-in state [:borrowers [:process :s15-cleanup-process]
                          :status])))
    (is (= #{"s15-cleanup-process"} @external))
    (is (zero? @calls))
    (is (kernel/valid-state? state))))

(deftest cleanup-required-timeout-is-admitted-and-terminal
  (let [{:keys [runtime journal external]} (s15-partial-process-fixture)
        result (coordinator/submit-command!
                runtime {:command/type :progress/timeout :kind :process
                         :id :s15-cleanup-process :now 1}
                "s16-cleanup-timeout")
        state (coordinator/read-kernel-state runtime)]
    (is (= :manual-reconciliation (:status result)))
    (is (= :manual-reconciliation
           (get-in state [:processes :s15-cleanup-process :status])))
    (is (= :released
           (get-in state [:borrowers [:process :s15-cleanup-process]
                          :status])))
    (is (= #{"s15-cleanup-process"} @external))
    (is (empty? (filter #(and (= :process (:kind %))
                              (= :s15-cleanup-process (:id %)))
                        (progress/pending-obligations state))))
    (is (progress/quiescent? state))
    (is (= state (coordinator/restore-state journal)))
    (is (kernel/valid-state? state))))

(deftest completed-task-id-cannot-aba-or-task-epoch-binds-terminal
  (let [{:keys [runtime journal process-id]} (s15-running-logical-process)]
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin
              :process/id process-id :task/id :s16-consume-once}
     "s16-task-begin")
    (coordinator/submit-command!
     runtime {:command/type :process/task-complete
              :process/id process-id :task/id :s16-consume-once
              :result {:ok true}}
     "s16-task-complete")
    (let [offset (journal/last-offset journal)
          error (try
                  (coordinator/submit-command!
                   runtime {:command/type :process/task-begin
                            :process/id process-id
                            :task/id :s16-consume-once}
                   "s16-task-reuse")
                  nil
                  (catch clojure.lang.ExceptionInfo error error))
          state (coordinator/read-kernel-state runtime)]
      (is (= :process/task-duplicate (:error/type (ex-data error))))
      (is (= offset (journal/last-offset journal)))
      (is (contains? (get-in state [:processes process-id :task-ids])
                     :s16-consume-once))
      (is (empty? (get-in state [:processes process-id :in-flight])))
      (is (kernel/valid-state? state)))))

(deftest stale-task-terminal-cannot-complete-a-new-lifecycle
  (let [{:keys [runtime journal process-id]} (s15-running-logical-process)]
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin
              :process/id process-id :task/id :s16-stale}
     "s16-stale-begin")
    (coordinator/submit-command!
     runtime {:command/type :process/task-cancel
              :process/id process-id :task/id :s16-stale
              :reason :first-lifecycle-ended}
     "s16-stale-cancel")
    (let [offset (journal/last-offset journal)
          errors
          (mapv
           (fn [[request command]]
             (try
               (coordinator/submit-command! runtime command request)
               nil
               (catch clojure.lang.ExceptionInfo error error)))
           [["s16-stale-rebegin"
             {:command/type :process/task-begin :process/id process-id
              :task/id :s16-stale}]
            ["s16-stale-terminal"
             {:command/type :process/task-complete :process/id process-id
              :task/id :s16-stale :result {:late true}}]])
          state (coordinator/read-kernel-state runtime)]
      (is (= [:process/task-duplicate :process/task-missing]
             (mapv #(-> % ex-data :error/type) errors)))
      (is (= offset (journal/last-offset journal)))
      (is (= :process/task-cancelled
             (:event/type (last (:process-task-history state)))))
      (is (kernel/valid-state? state)))))

(deftest journal-request-event-matches-batch-envelope
  (let [memory (journal/memory-journal)
        valid (test-journal-batch
               "s16-envelope" 0 [(s15-event :s16-envelope-event)]
               {:status :recorded})
        bad (assoc valid :reply {:status :different})
        error (try
                (journal/append-batch! memory bad)
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :journal/request-envelope (:error/type (ex-data error))))
    (is (zero? (journal/last-offset memory)))
    (is (nil? (journal/batch-by-request memory "s16-envelope")))))

(deftest journal-rejects-missing-unknown-or-noncurrent-event-envelope
  (doseq [[label event]
          [["missing" {:event/id :s16-missing :event/schema 1}]
           ["unknown" {:event/id :s16-unknown :event/schema 1
                       :event/type :unknown/future}]
           ["noncurrent" {:event/id :s16-future :event/schema 2
                          :event/type :audit/recorded
                          :record {:audit/type :s16/future}}]]]
    (testing label
      (let [memory (journal/memory-journal)
            batch (test-journal-batch label 0 [event] {:status :recorded})
            error (try
                    (journal/append-batch! memory batch)
                    nil
                    (catch clojure.lang.ExceptionInfo error error))]
        (is (= :journal/event-schema (:error/type (ex-data error))))
        (is (zero? (journal/last-offset memory)))))))

(deftest memory-file-restart-checkpoint-compaction-share-semantic-admission
  (let [path (.toString (Files/createTempFile
                         "cordure-s16-semantic" ".edn"
                         (make-array FileAttribute 0)))
        checkpoint-path (.toString (Files/createTempFile
                                    "cordure-s16-checkpoint" ".edn"
                                    (make-array FileAttribute 0)))
        memory (journal/memory-journal)
        file (journal/file-journal path)
        valid (test-journal-batch
               "s16-semantic" 0 [(s15-event :s16-semantic-event)]
               {:status :recorded})]
    (doseq [backend [memory file]]
      (is (= :appended (:status (journal/append-batch! backend valid)))))
    (let [offset (journal/last-offset file)
          cp (journal/write-checkpoint!
              checkpoint-path {:checkpoint/id :s16-semantic-checkpoint
                               :journal/offset offset :state {:ok true}})]
      (is (= cp (journal/read-checkpoint checkpoint-path)))
      (is (= 0 (:removed
                (journal/compact-file-journal! file offset
                                               (constantly false))))))
    (is (= (journal/read-batches memory 0 nil)
           (journal/read-batches (journal/file-journal path) 0 nil)))
    (let [stored (first (journal/read-batches file 0 nil))
          divergent-semantic (assoc stored :reply {:status :divergent})
          divergent (assoc divergent-semantic :batch/hash
                           (canonical/sha256
                            (dissoc divergent-semantic :batch/hash)))]
      (s15-write-frames! path [divergent])
      (let [restarted (journal/file-journal path)]
        (is (zero? (journal/last-offset restarted)))
        (is (empty? (journal/read-batches restarted 0 nil)))
        (is (zero? (.length (java.io.File. path))))))))

;; Round 17: close terminal Process authority, durable Command delivery, task
;; causal construction, and command-proved Journal replay/migration.

(deftest external-process-failed-or-revoked-remains-cleanup-obligation
  (doseq [terminal [:failed :revoked]]
    (testing (name terminal)
      (let [{:keys [runtime build]} (fixture-runtime)
            boundary (adapter/mock-adapter)
            {:keys [dispatch]}
            (start-s11-process! runtime build boundary :mock
                                [:s17-process terminal])]
        (coordinator/submit-command!
         runtime {:command/type :process/change-status
                  :process/id [:s17-process terminal] :status terminal}
         (str "s17-process-" (name terminal)))
        (let [state (coordinator/read-kernel-state runtime)]
          (is (= :live
                 (get-in state
                         [:borrowers [:process [:s17-process terminal]]
                          :status])))
          (is (some #(and (= :process (:kind %))
                          (= [:s17-process terminal] (:id %)))
                    (progress/pending-obligations state)))
          (is (false? (progress/quiescent? state)))
          (is (kernel/valid-state? state)))
        (lifecycle/stop-process! runtime dispatch [:s17-process terminal]
                                 (str "s17-process-clean-" (name terminal)))))))

(deftest external-process-stopped-requires-completed-recovery-or-absent-receipt
  (let [{:keys [runtime build journal]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        {:keys [dispatch]}
        (start-s11-process! runtime build boundary :mock :s17-stop-evidence)]
    (coordinator/submit-command!
     runtime {:command/type :process/change-status
              :process/id :s17-stop-evidence :status :failed}
     "s17-stop-failed")
    (let [offset (journal/last-offset journal)
          error (try
                  (coordinator/submit-command!
                   runtime {:command/type :process/change-status
                            :process/id :s17-stop-evidence :status :stopped}
                   "s17-stop-bypass")
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      (is (= :process/terminal-evidence-required
             (:error/type (ex-data error))))
      (is (= offset (journal/last-offset journal)))
      (is (= :failed
             (get-in (coordinator/read-kernel-state runtime)
                     [:processes :s17-stop-evidence :status]))))
    (lifecycle/stop-process! runtime dispatch :s17-stop-evidence
                             "s17-stop-authorized")
    (let [state (coordinator/read-kernel-state runtime)
          recovery-id (get-in state [:processes :s17-stop-evidence
                                     :recovery/id])]
      (is (= :stopped
             (get-in state [:processes :s17-stop-evidence :status])))
      (is (= :completed (get-in state [:recoveries recovery-id :status])))
      (is (kernel/valid-state? state)))))

(deftest late-token-result-without-dispatcher-durably-manualizes-or-is-rejected
  (let [{:keys [runtime journal external calls app-runtime]}
        (s16-late-command-fixture)
        offset (journal/last-offset journal)
        error (try
                (application/deliver-command-result!
                 runtime app-runtime :unused :s16-late-run
                 {:command/id :s16-late-command} {} :schema/v1 0)
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :command/result-dispatcher-required
           (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (empty? @calls))
    (is (= #{:s16-late-token} @external))
    (is (empty? (:recoveries (coordinator/read-kernel-state runtime))))))

(deftest closed-run-command-receipt-is-supervisor-discoverable-cleanup
  (let [{:keys [journal boundary external calls]}
        (s16-late-command-fixture)
        fresh (trusted-replayed-runtime journal)
        report (supervisor/recover-runtime!
                {:runtime fresh :bootstrap-secret bootstrap-secret
                 :adapters {:s16-late boundary} :policies {}})
        state (coordinator/read-kernel-state fresh)
        recovery-id (get-in state [:commands :s16-late-command
                                   :late-recovery/id])]
    (is (empty? (:errors report)))
    (is (some #(and (= :late-command-cleanup (:kind %))
                    (= :s16-late-command (:id %)))
              (:completed report)))
    (is (= [:s16-late-token] @calls))
    (is (empty? @external))
    (is (= :completed (get-in state [:recoveries recovery-id :status])))
    (is (kernel/valid-state? state))))

(defn- s17-active-result-fixture []
  (let [{:keys [runtime journal build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        app-runtime (reducer/reducer-runtime (root/memory-root-store)
                                             (reducer/application-log))
        step (fn [state _ event]
               {:state (if (= :command/result (:event/type event))
                         (update state :deliveries (fnil conj [])
                                 (:command/id event))
                         state)
                :facts []
                :commands (if (= :request (:event/type event))
                            [(:command event)] [])
                :outbox []})
        plan (fn [domain]
               {:state/domain domain :mode :versioned :schema :s17/v1
                :read-compat #{:s17/v1} :write-compat #{:s17/v1}
                :migration nil :rollback-policy :select-root
                :fencing :required})]
    (stage-and-activate! runtime build :s17-active-g :s17-active-a)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :s17-active-g :fence])
          grant {:grant/id :s17-active-grant :generation/id :s17-active-g
                 :activation/id :s17-active-a :domain :production
                 :operations #{:mock/read} :fence fence}
          intent {:intent/id :s17-active-intent
                  :operation/id :s17-active-operation
                  :generation/id :s17-active-g
                  :activation/id :s17-active-a
                  :grant/id :s17-active-grant :domain :production
                  :adapter :mock :operation :mock/read
                  :idempotency-key "s17-active" :payload {:value 17}
                  :recovery-policy :retain :fence fence}
          command {:command/id :s17-active-command
                   :command/type :mock/read :lease-ids #{}
                   :root-ids #{} :intent intent}
          dispatch (trusted-dispatcher runtime {:mock boundary}
                                               {[:mock :mock/read] :recoverable})]
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "s17-active-grant")
      (coordinator/submit-command! runtime
                                   {:command/type :run/begin
                                    :run/id :s17-active-run}
                                   "s17-active-run")
      (doseq [domain [:s17-intended :s17-other]]
        (reducer/register-domain!
         app-runtime domain step (plan domain)
         (root/make-root :application-state :s17/v1 {:deliveries []}) fence))
      (let [result (application/execute-reducer-output!
                    runtime app-runtime dispatch :s17-intended
                    :s17-active-run {}
                    {:event/type :request :command command}
                    :s17/v1 fence "s17-active")]
        {:runtime runtime :journal journal :app-runtime app-runtime
         :dispatch dispatch :fence fence
         :command-result (first (:command-results result))}))))

(deftest active-command-result-delivery-is-consume-once
  (let [{:keys [runtime journal app-runtime fence command-result]}
        (s17-active-result-fixture)
        deliver #(application/deliver-command-result!
                  runtime app-runtime :s17-intended :s17-active-run
                  command-result {} :s17/v1 fence)
        first-result (deliver)
        first-root (:root/id (reducer/domain-root app-runtime :s17-intended))
        second-result (deliver)
        second-root (:root/id (reducer/domain-root app-runtime :s17-intended))
        fresh (trusted-replayed-runtime journal)
        restarted (application/deliver-command-result!
                   fresh app-runtime :s17-intended :s17-active-run
                   command-result {} :s17/v1 fence)
        state (coordinator/read-kernel-state fresh)]
    (is (not (:duplicate? first-result)))
    (is (true? (:duplicate? second-result)))
    (is (true? (:duplicate? restarted)))
    (is (= first-root second-root
           (:root/id (reducer/domain-root app-runtime :s17-intended))))
    (is (= [:s17-active-command]
           (get-in (reducer/domain-root app-runtime :s17-intended)
                   [:root/content :deliveries])))
    (is (= :s17-active-command
           (get-in state [:commands :s17-active-command :command/id])))
    (is (map? (get-in state [:commands :s17-active-command
                             :result/delivery])))
    (is (kernel/valid-state? state))))

(deftest active-command-result-target-domain-is-kernel-pinned
  (let [{:keys [runtime journal app-runtime fence command-result]}
        (s17-active-result-fixture)
        offset (journal/last-offset journal)
        other-root (:root/id (reducer/domain-root app-runtime :s17-other))
        error (try
                (application/deliver-command-result!
                 runtime app-runtime :s17-other :s17-active-run
                 command-result {} :s17/v1 fence)
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :command/result-target-mismatch
           (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (= other-root (:root/id (reducer/domain-root app-runtime :s17-other))))
    (is (nil? (get-in (coordinator/read-kernel-state runtime)
                      [:commands :s17-active-command :result/delivery])))))

(deftest process-token-handler-version-matches-adapter-contract-at-receipt-admission
  (let [{:keys [error calls external state]}
        (s15-invalid-process-receipt
         #(assoc-in % [:recovery-token :handler] :mock/release))]
    (is (= :dispatcher/invalid-adapter-result
           (:error/type (ex-data error))))
    (is (zero? calls))
    (is (= #{"s15-real-process"} external))
    (is (empty? (:trusted-receipt-ids state)))
    (is (not= :cleanup-required
              (get-in state [:processes :s15-subject-process :status])))
    (is (kernel/valid-state? state))))

(deftest manual-process-recovery-terminalizes-linked-stopping-process
  (let [{:keys [runtime external]} (s15-partial-process-fixture)
        no-adapter (trusted-dispatcher runtime {} {})
        error (try
                (lifecycle/stop-process!
                 runtime no-adapter :s15-cleanup-process "s17-manual-stop")
                nil
                (catch clojure.lang.ExceptionInfo error error))
        state (coordinator/read-kernel-state runtime)
        recovery-id (get-in state [:processes :s15-cleanup-process
                                   :recovery/id])]
    (is (= :recovery/missing-adapter (:error/type (ex-data error))))
    (is (= :manual-reconciliation
           (get-in state [:recoveries recovery-id :status])))
    (is (= :manual-reconciliation
           (get-in state [:processes :s15-cleanup-process :status])))
    (is (= :released
           (get-in state [:borrowers [:process :s15-cleanup-process]
                          :status])))
    (is (= #{"s15-cleanup-process"} @external))
    (is (empty? (filter #(and (= :process (:kind %))
                              (= :s15-cleanup-process (:id %)))
                        (progress/pending-obligations state))))
    (is (kernel/valid-state? state))))

(deftest process-register-rejects-task-ids-and-in-flight
  (doseq [field [:task-ids :in-flight]]
    (testing (name field)
      (let [{:keys [runtime journal build]} (fixture-runtime)
            _ (stage-and-activate! runtime build :s17-task-g :s17-task-a)
            offset (journal/last-offset journal)
            error (try
                    (coordinator/submit-command!
                     runtime {:command/type :process/register
                              :process (assoc
                                        {:process/id [:s17-ghost field]
                                         :generation/id :s17-task-g
                                         :activation/id :s17-task-a
                                         :lease-ids #{} :root-ids #{}}
                                        field #{:ghost})}
                     (str "s17-ghost-" (name field)))
                    nil
                    (catch clojure.lang.ExceptionInfo error error))]
        (is (= :process/raw-provenance (:error/type (ex-data error))))
        (is (= offset (journal/last-offset journal)))
        (is (nil? (get-in (coordinator/read-kernel-state runtime)
                          [:processes [:s17-ghost field]])))))))

;; Round 18: exact Process evidence, trusted result delivery, durable progress,
;; nondestructive Journal versioning, and Catalog-owned Process contracts.

(deftest process-register-rejects-orphan-inspection-receipt-id
  (let [{:keys [runtime journal build]} (fixture-runtime)
        _ (stage-and-activate! runtime build :s18-register-g :s18-register-a)
        offset (journal/last-offset journal)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :process/register
                          :process {:process/id :s18-register-process
                                    :generation/id :s18-register-g
                                    :activation/id :s18-register-a
                                    :lease-ids #{} :root-ids #{}
                                    :orphan/inspection-receipt-id
                                    :receipt-from-another-process}}
                 "s18-register-injection")
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :process/raw-provenance (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (nil? (get-in (coordinator/read-kernel-state runtime)
                      [:processes :s18-register-process])))))

(deftest stopped-process-rejects-absent-receipt-for-another-subject
  (let [{:keys [runtime journal build]} (fixture-runtime)
        _ (start-s11-process! runtime build (adapter/mock-adapter)
                              :mock :s18-stop-process)
        _ (coordinator/submit-command!
           runtime {:command/type :process/change-status
                    :process/id :s18-stop-process :status :failed}
           "s18-cross-subject-failed")
        offset (journal/last-offset journal)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :process/change-status
                          :process/id :s18-stop-process :status :stopped
                          :inspection/receipt-id :another-subject-receipt}
                 "s18-cross-subject-stop")
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :process/terminal-evidence-required
           (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (= :failed
           (get-in (coordinator/read-kernel-state runtime)
                   [:processes :s18-stop-process :status])))))

(deftest stopped-process-revalidates-current-inspection-authority
  (let [{:keys [runtime journal build]} (fixture-runtime)
        _ (start-s11-process! runtime build (adapter/mock-adapter)
                              :mock :s18-current-process)
        _ (coordinator/submit-command!
           runtime {:command/type :process/change-status
                    :process/id :s18-current-process :status :failed}
           "s18-current-inspection-failed")
        offset (journal/last-offset journal)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :process/change-status
                          :process/id :s18-current-process :status :stopped}
                 "s18-stop-without-current-evidence")
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :process/terminal-evidence-required
           (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest public-command-result-delivered-cannot-forge-reducer-effect
  (let [{:keys [runtime journal command-result]} (s17-active-result-fixture)
        state (coordinator/read-kernel-state runtime)
        command (get-in state [:commands (:command/id command-result)])
        receipt (application/authoritative-command-receipt
                 state command command-result)
        offset (journal/last-offset journal)
        error (try
                (coordinator/submit-command!
                 runtime {:command/type :command/result-delivered
                          :command/id (:command/id command-result)
                          :delivery/id (get-in command [:result/target :delivery/id])
                          :receipt/id (:receipt/id receipt)}
                 "s18-forged-result-marker")
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :command/result-delivery-ingress-required
           (:error/type (ex-data error))))
    (is (= offset (journal/last-offset journal)))
    (is (nil? (get-in (coordinator/read-kernel-state runtime)
                      [:commands (:command/id command-result) :result/delivery])))))

(deftest command-delivery-is-single-across-independent-reducer-runtimes
  (let [{:keys [runtime app-runtime fence command-result]}
        (s17-active-result-fixture)
        registration (get @(:domains app-runtime) :s17-intended)
        other (reducer/reducer-runtime (root/memory-root-store)
                                       (reducer/application-log))
        initial (root/make-root :application-state :s17/v1 {:deliveries []})]
    (reducer/register-domain! other :s17-intended (:reducer registration)
                              (:state-plan registration) initial fence)
    (let [error (try
                  (application/deliver-command-result!
                   runtime other :s17-intended :s17-active-run command-result
                   {} :s17/v1 fence)
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      (is (= :command/result-target-mismatch
             (:error/type (ex-data error))))
      (is (= [] (get-in (reducer/domain-root other :s17-intended)
                        [:root/content :deliveries]))))
    (application/deliver-command-result!
     runtime app-runtime :s17-intended :s17-active-run command-result
     {} :s17/v1 fence)
    (is (= [:s17-active-command]
           (get-in (reducer/domain-root app-runtime :s17-intended)
                   [:root/content :deliveries])))))

(deftest delivery-reservation-survives-effect-before-marker-crash
  (let [{:keys [runtime app-runtime fence command-result]}
        (s17-active-result-fixture)
        error (try
                (binding [checkpoint/*checkpoint-hook*
                          (fn [point _]
                            (when (= :application/result-effect-recorded point)
                              (throw (ex-info "crash" {:error/type :test/crash}))))]
                  (application/deliver-command-result!
                   runtime app-runtime :s17-intended :s17-active-run
                   command-result {} :s17/v1 fence))
                nil
                (catch clojure.lang.ExceptionInfo error error))]
    (is (= :test/crash (:error/type (ex-data error))))
    (is (map? (get-in (coordinator/read-kernel-state runtime)
                      [:commands :s17-active-command
                       :result/delivery-reservation])))
    (is (nil? (get-in (coordinator/read-kernel-state runtime)
                      [:commands :s17-active-command :result/delivery])))
    (is (true? (:duplicate?
                (application/deliver-command-result!
                 runtime app-runtime :s17-intended :s17-active-run
                 command-result {} :s17/v1 fence))))
    (is (= [:s17-active-command]
           (get-in (reducer/domain-root app-runtime :s17-intended)
                   [:root/content :deliveries])))))

(deftest completed-undelivered-command-remains-borrower-and-progress-obligation
  (let [{:keys [runtime]} (s17-active-result-fixture)
        state (coordinator/read-kernel-state runtime)]
    (is (= :live (get-in state [:borrowers [:command :s17-active-command]
                                :status])))
    (is (some #(and (= :command (:kind %))
                    (= :s17-active-command (:id %)))
              (progress/pending-obligations state)))
    (is (false? (progress/quiescent? state)))))

(deftest supervisor-finds-late-cleanup-for-running-run-in-revoked-generation
  (let [{:keys [runtime]} (s16-late-command-fixture false)]
    (coordinator/submit-command!
     runtime {:command/type :generation/revoke
              :generation/id :s16-late-g :reason :s18-test}
     "s18-revoke-live-run")
    (is (= [{:run/id :s16-late-run :command/id :s16-late-command}]
           (:late-cleanups
            (supervisor/recovery-plan
             (coordinator/read-kernel-state runtime)))))))

(deftest revoked-generation-late-result-durably-cleans-or-manualizes
  (let [{:keys [runtime dispatch app-runtime external]}
        (s16-late-command-fixture false)]
    (coordinator/submit-command!
     runtime {:command/type :generation/revoke
              :generation/id :s16-late-g :reason :s18-test}
     "s18-revoke-cleanup")
    (let [result (application/deliver-command-result!
                  runtime app-runtime :unused :s16-late-run
                  {:command/id :s16-late-command} {} :schema/v1 0 dispatch)
          state (coordinator/read-kernel-state runtime)]
      (is (or (:cleaned? result) (:manual? result)))
      (is (empty? @external))
      (is (= :released
             (get-in state [:borrowers [:command :s16-late-command]
                            :status])))
      (is (not-any? #(= :s16-late-command (:id %))
                    (progress/pending-obligations state))))))

(deftest pre-witness-file-journal-upgrade-migrates-or-fails-nondestructively
  (let [path (.toString (Files/createTempFile
                         "cordure-s18-legacy" ".edn"
                         (make-array FileAttribute 0)))
        current (s15-stored-batch "s18-legacy" 0 [])
        semantic (dissoc current :journal/format-version :batch/hash)
        legacy (assoc semantic :batch/hash (canonical/sha256 semantic))]
    (s15-write-frames! path [legacy])
    (let [before (Files/readAllBytes (.toPath (java.io.File. path)))
          error (try (journal/file-journal path) nil
                     (catch clojure.lang.ExceptionInfo error error))
          after (Files/readAllBytes (.toPath (java.io.File. path)))]
      (is (= :journal/format-unsupported (:error/type (ex-data error))))
      (is (= (vec before) (vec after)))
      (is (true? (:journal/nondestructive? (ex-data error)))))))

(deftest hash-valid-incompatible-journal-is-never-truncated-on-open
  (let [path (.toString (Files/createTempFile
                         "cordure-s18-future" ".edn"
                         (make-array FileAttribute 0)))
        current (s15-stored-batch "s18-future" 0 [])
        semantic (assoc (dissoc current :batch/hash)
                        :journal/format-version 999)
        future (assoc semantic :batch/hash (canonical/sha256 semantic))]
    (s15-write-frames! path [future])
    (let [before (Files/readAllBytes (.toPath (java.io.File. path)))
          error (try (journal/file-journal path) nil
                     (catch clojure.lang.ExceptionInfo error error))]
      (is (= :journal/format-unsupported (:error/type (ex-data error))))
      (is (= (vec before)
             (vec (Files/readAllBytes (.toPath (java.io.File. path)))))))))

(defn- s18-custom-process-runtime []
  (let [key [:s18-custom :process/start :release]
        semantic (-> catalog
                     (dissoc :catalog/id)
                     (assoc-in [:adapter-contracts key]
                               {:adapter-contract/version 1
                                :adapter :s18-custom
                                :operation :process/start
                                :recovery/type :release
                                :handler :s18-custom/release
                                :handler/version 2}))
        custom-catalog (assoc semantic :catalog/id
                              (canonical/content-id :catalog semantic))
        normalized (program/normalize-program custom-catalog program-form)
        build (program/build-artifact
               custom-catalog (program/validate-ir custom-catalog normalized)
               :jvm)
        store (journal/memory-journal)
        runtime (coordinator/trusted-coordinator store [custom-catalog]
                                                 bootstrap-secret)
        boundary
        (reify adapter/BoundaryAdapter
          (execute! [_ intent]
            (let [identity (test-process-identity intent 181)
                  external-ref "s18-custom-process"]
              (canonical/with-content-id
               :receipt :receipt/id
               {:result/version adapter/adapter-result-version
                :result/type :execute
                :subject/id (adapter/intent-subject-id intent)
                :intent/id (:intent/id intent)
                :operation/id (:operation/id intent)
                :status :succeeded :external-ref external-ref
                :result {:pid 181 :process/identity identity}
                :recovery-token
                {:recovery/id :s18-custom-token :recovery/type :release
                 :adapter :s18-custom :handler :s18-custom/release
                 :handler/version 2 :catalog/id (:catalog/id intent)
                 :fence (:fence intent)
                 :payload {:external-ref external-ref
                           :process/identity identity}}})))
          (reconcile! [_ intent]
            (adapter/reconciliation-outcome intent :unknown))
          (recover! [_ token]
            (adapter/recovery-outcome token :recovered))
          (inspect! [_ external-ref]
            (adapter/inspection-outcome external-ref :present)))]
    (coordinator/submit-command!
     runtime {:command/type :program/register :program normalized}
     "s18-custom-program")
    (coordinator/submit-command!
     runtime {:command/type :build/register :build build}
     "s18-custom-build")
    (stage-and-activate! runtime build :s11-process-g :s11-process-a)
    (start-s11-process! runtime build boundary :s18-custom :s18-custom-process)
    {:runtime runtime :journal store :catalog custom-catalog}))

(deftest process-handler-version-is-derived-from-trusted-catalog-contract
  (let [{:keys [runtime]} (s18-custom-process-runtime)
        token (get-in (coordinator/read-kernel-state runtime)
                      [:processes :s18-custom-process :start/provenance
                       :recovery-token])]
    (is (= :s18-custom/release (:handler token)))
    (is (= 2 (:handler/version token)))
    (is (kernel/valid-state? (coordinator/read-kernel-state runtime)))))

(deftest custom-process-adapter-contract-survives-restart
  (let [{:keys [journal catalog]} (s18-custom-process-runtime)
        fresh (coordinator/trusted-coordinator journal [catalog] bootstrap-secret)
        token (get-in (coordinator/read-kernel-state fresh)
                      [:processes :s18-custom-process :start/provenance
                       :recovery-token])]
    (is (= [:s18-custom/release 2]
           [(:handler token) (:handler/version token)]))
    (is (kernel/valid-state? (coordinator/read-kernel-state fresh)))))

(def ^:private mutation-runner-case
  {:id :generation/duplicate-root-role
   :test/var 'ca.jhuo.cordure-test/root-pin-counts-preserve-duplicate-generation-root-roles
   :expected {:root-pin-count 2}})
(def ^:private mutation-runner-clean-report
  {:test/vars [] :tests 0 :assertions 0 :failures 0 :errors 0})
(def ^:private mutation-runner-result
  (assoc mutation-runner-case :actual {:root-pin-count 2}))
(defn- mutation-runner-error-type [matrix report]
  (try
    (with-redefs [gate-evidence/run-vars! (fn [_] report)]
      (gate-evidence/run-mutation-matrix! matrix))
    nil
    (catch clojure.lang.ExceptionInfo error
      (:error/type (ex-data error)))))
(defn- mutation-validation-error-type [matrix report results]
  (try
    (@#'gate-evidence/validate-mutation-run! matrix report results)
    nil
    (catch clojure.lang.ExceptionInfo error
      (:error/type (ex-data error)))))

(deftest mutation-gate-rejects-a-missing-gate
  (is (= :gate-evidence/gate-missing
         (mutation-runner-error-type
          {:cases [mutation-runner-case]} mutation-runner-clean-report))))

(deftest mutation-gate-rejects-a-declared-and-actual-failure
  (let [report (assoc mutation-runner-clean-report :failures 1)]
    (is (= :gate-evidence/gate-not-clean
           (mutation-runner-error-type
            {:cases [mutation-runner-case] :gate report} report)))))

(deftest mutation-gate-rejects-a-declared-and-actual-error
  (let [report (assoc mutation-runner-clean-report :errors 1)]
    (is (= :gate-evidence/gate-not-clean
           (mutation-runner-error-type
            {:cases [mutation-runner-case] :gate report} report)))))

(deftest mutation-gate-requires-exact-runtime-case-results
  (let [matrix {:cases [mutation-runner-case]
                :gate mutation-runner-clean-report}]
    (is (= :gate-evidence/case-coverage
           (mutation-validation-error-type matrix mutation-runner-clean-report [])))
    (is (= :gate-evidence/case-duplicate
           (mutation-validation-error-type matrix mutation-runner-clean-report
                                           [mutation-runner-result
                                            mutation-runner-result])))
    (is (= :gate-evidence/case-result-mismatch
           (mutation-validation-error-type
            matrix mutation-runner-clean-report
            [(assoc mutation-runner-result :actual {:root-pin-count 1})])))))

(deftest round17-gate-evidence-count-is-runner-generated
  (let [report
        (gate-evidence/run-vars!
         [#'process-register-rejects-orphan-inspection-receipt-id])]
    (is (= 1 (:tests report)))
    (is (= 3 (:assertions report)))
    (is (zero? (:failures report)))
    (is (zero? (:errors report)))
    (is (= (:evidence/id report)
           (:evidence/id
            (canonical/with-content-id
             :gate-evidence :evidence/id
             (dissoc report :evidence/id)))))))

(deftest every-process-task-terminal-has-one-durable-begun-predecessor
  (let [{:keys [runtime journal process-id]} (s15-running-logical-process)]
    (coordinator/submit-command!
     runtime {:command/type :process/task-begin :process/id process-id
              :task/id :s17-causal-task}
     "s17-causal-begin")
    (coordinator/submit-command!
     runtime {:command/type :process/task-complete :process/id process-id
              :task/id :s17-causal-task :result :done}
     "s17-causal-complete")
    (let [events (vec (mapcat :events (journal/read-batches journal 0 nil)))
          begin-indexes (keep-indexed
                         #(when (and (= :process/task-begun (:event/type %2))
                                     (= :s17-causal-task (:task/id %2))) %1)
                         events)
          terminal-index (first
                          (keep-indexed
                           #(when (and (= :process/task-completed
                                          (:event/type %2))
                                       (= :s17-causal-task (:task/id %2))) %1)
                           events))
          replayed (trusted-replayed-runtime journal)]
      (is (= 1 (count begin-indexes)))
      (is (< (first begin-indexes) terminal-index))
      (is (= :done
             (:result (last (:process-task-history
                             (coordinator/read-kernel-state replayed))))))
      (is (kernel/valid-state? (coordinator/read-kernel-state replayed))))))

(defn- s17-reidentify-batch [batch events]
  (let [request-key (:request-key batch)
        events (mapv (fn [index event]
                       (let [body (dissoc event :event/id :event/schema)]
                         (assoc event :event/id
                                (canonical/content-id
                                 :event {:request-key request-key
                                         :index index :event body}))))
                     (range) events)]
    (assoc batch :events events :batch/id (journal/batch-id request-key events))))

(deftest journal-rejects-known-event-with-invalid-exact-payload-or-id
  (let [valid (test-journal-batch
               "s17-invalid-audit" 0
               [{:event/type :audit/recorded :event/schema 1
                 :record {:audit/type :s17/valid}}]
               {:status :recorded})
        missing-record
        (s17-reidentify-batch valid
                             (assoc (:events valid) 0
                                    (dissoc (first (:events valid)) :record)))
        wrong-id (-> valid
                     (assoc-in [:events 0 :event/id] :forged-event-id)
                     (assoc :batch/id
                            (journal/batch-id
                             (:request-key valid)
                             (assoc (:events valid) 0
                                    (assoc (first (:events valid))
                                           :event/id :forged-event-id)))))]
    (doseq [[expected batch]
            [[:journal/event-payload missing-record]
             [:journal/event-schema wrong-id]]]
      (let [memory (journal/memory-journal)
            error (try
                    (journal/append-batch! memory batch)
                    nil
                    (catch clojure.lang.ExceptionInfo error error))]
        (is (= expected (:error/type (ex-data error))))
        (is (zero? (journal/last-offset memory)))))))

(deftest replay-rejects-causally-unreachable-event-batch
  (let [memory (journal/memory-journal)
        valid (test-journal-batch
               "s17-unreachable" 0
               [{:event/type :audit/recorded :event/schema 1
                 :record {:audit/type :s17/actual}}]
               {:status :recorded})
        request (peek (:events valid))
        forged (assoc request :command
                      {:command/type :audit/record
                       :record {:audit/type :s17/different}})
        batch (s17-reidentify-batch
               valid (assoc (:events valid) (dec (count (:events valid))) forged))]
    (is (= :appended (:status (journal/append-batch! memory batch))))
    (let [error (try
                  (coordinator/coordinator memory)
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      (is (= :journal/unproducible-batch
             (:error/type (ex-data error)))))))

(deftest migration-preserves-or-migrates-request-envelope-atomically
  (let [memory (journal/memory-journal)
        base (test-journal-batch
              "s17-migration" 0
              [{:event/type :audit/recorded :event/schema 0
                :record {:audit/type :s17/migration}}]
              {:status :recorded})
        request-index (dec (count (:events base)))
        old-request (assoc (peek (:events base)) :event/schema 0)
        batch (s17-reidentify-batch
               base (assoc (:events base) request-index old-request))]
    (journal/append-batch! memory batch)
    (let [migrations
          {[:audit/recorded 0] #(assoc % :event/schema 1)
           [:request/committed 0]
           (fn [event]
             (let [event (assoc event :event/schema 1
                                :reply {:status :migrated})
                   body (dissoc event :event/id :event/schema)]
               (assoc event :event/id
                      (canonical/content-id
                       :event {:request-key "s17-migration"
                               :index request-index :event body}))))}
          error (try
                  (coordinator/coordinator memory (kernel/initial-state)
                                           migrations 1)
                  nil
                  (catch clojure.lang.ExceptionInfo error error))]
      (is (= :journal/request-envelope (:error/type (ex-data error))))
      (is (= {:status :recorded}
             (:reply (journal/batch-by-request memory "s17-migration")))))))

(deftest memory-file-restart-checkpoint-compaction-share-post-migration-admission
  (let [path (.toString (Files/createTempFile
                         "cordure-s17-migration" ".edn"
                         (make-array FileAttribute 0)))
        memory (journal/memory-journal)
        file (journal/file-journal path)
        batch (test-journal-batch
               "s17-migration-valid" 0
               [{:event/type :audit/recorded :event/schema 0
                 :record {:audit/type :s17/migrated-valid}}]
               {:status :recorded})
        migrations {[:audit/recorded 0] #(assoc % :event/schema 1)}]
    (doseq [backend [memory file]]
      (is (= :appended (:status (journal/append-batch! backend batch)))))
    (let [memory-state (coordinator/restore-state
                        memory (kernel/initial-state) migrations 1)
          file-state (coordinator/restore-state
                      (journal/file-journal path) (kernel/initial-state)
                      migrations 1)]
      (is (= memory-state file-state))
      (is (= [{:audit/type :s17/migrated-valid}] (:audit file-state))))
    (is (= 0 (:removed
              (journal/compact-file-journal! file 2 (constantly false)))))
    (is (= (coordinator/restore-state
            memory (kernel/initial-state) migrations 1)
           (coordinator/restore-state
            (journal/file-journal path) (kernel/initial-state)
            migrations 1)))))
