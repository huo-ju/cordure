(ns ca.jhuo.cordure-test
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.adapter.database :as database-adapter]
            [ca.jhuo.cordure.adapter.database-file :as file-database]
            [ca.jhuo.cordure.adapter.process :as process-adapter]
            [ca.jhuo.cordure.adapter.workspace :as workspace-adapter]
            [ca.jhuo.cordure.application :as application]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.capability :as capability]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.examples :as examples]
            [ca.jhuo.cordure.fold :as fold]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.merkle :as merkle]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.progress :as progress]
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
            [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [cordure.reference-paper-model :as paper])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def catalog
  (let [semantic {:node-types #{:value :fact-producer :reducer :process
                                :resource :switch :emission :legacy}
                  :compiler/version "2"
                  :adapter-contracts {}}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions
   {:provider {:kind :resource :provides {:service :interface/service-v1}}
    :consumer {:kind :process :requires {:service :interface/service-v1}}}
   :wiring {:consumer/service :provider}
   :resources {}
   :policies {}})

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
  (let [macro-catalog (assoc catalog :macros
                             {'increment {:params '[x] :template '(+ x 1)}})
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
                          :handler :custom/recover :handler/version 2})
               (catch clojure.lang.ExceptionInfo e e))))))))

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

(defn- fixture-runtime []
  (let [normalized (program/normalize-program catalog program-form)
        ir (program/validate-ir catalog normalized)
        build (program/build-artifact catalog ir :jvm)
        log (journal/memory-journal)
        runtime (coordinator/coordinator log)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register :program normalized}
                                 "register-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "register-build")
    {:runtime runtime :journal log :program normalized :build build}))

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
      (coordinator/submit-command! runtime
                                   {:command/type :generation/release
                                    :generation/id :released-g}
                                   "released-release")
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
                     (coordinator/submit-command!
                      runtime {:command/type :receipt/record :receipt receipt}
                      "banana-receipt")))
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
                :expected-root/id nil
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
    (let [restarted (coordinator/coordinator journal)]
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
    (let [checkpoint (coordinator/create-checkpoint! runtime :checkpoint-1 10 1)]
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
        batch {:batch/id :b1 :request-key :request-1 :expected-offset 0
               :events [{:event/type :test :event/id :test-event :event/schema 1}]
               :reply :ok}]
    (is (= :appended (:status (journal/append-batch! first-store batch))))
    (let [reopened (journal/file-journal path)]
      (is (= 1 (journal/last-offset reopened)))
      (is (= :ok (:reply (journal/batch-by-request reopened :request-1)))))))

(deftest durable-intent-and-adapter-contract
  (let [{:keys [runtime build]} (fixture-runtime)
        mock (adapter/mock-adapter)
        grant-base {:grant/id :grant-1 :generation/id :g1 :activation/id :a1
                    :domain :candidate :operations #{:process/start}}]
    (stage-candidate! runtime build :g1 :a1)
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :g1 :fence])
          grant (assoc grant-base :fence fence)]
      (coordinator/submit-command! runtime
                                 {:command/type :grant/register :grant grant}
                                 "grant")
      (let [intent {:intent/id :intent-1 :operation/id :operation-1
                  :generation/id :g1 :activation/id :a1 :grant/id :grant-1
                  :domain :candidate :adapter :process :operation :process/start
                  :idempotency-key "operation-1" :payload {:cmd ["worker"]}
                  :recovery-policy :required :fence fence}]
      (coordinator/submit-command! runtime
                                   {:command/type :intent/create :intent intent}
                                   "intent")
      (let [durable-intent (get-in (coordinator/read-kernel-state runtime)
                                   [:intents :intent-1])
            active-grant (get-in (coordinator/read-kernel-state runtime)
                                 [:grants :grant-1])
            receipt (adapter/execute! mock durable-intent)]
        (is (= :authorized
               (adapter/authorize-intent!
                (coordinator/read-kernel-state runtime)
                durable-intent active-grant :ephemeral fence)))
        (is (= receipt (adapter/reconcile! mock durable-intent)))
        (coordinator/submit-command! runtime
                                     {:command/type :receipt/record :receipt receipt}
                                     "receipt")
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
        (is (= :recovered
               (:status (adapter/recover! mock (:recovery-token receipt))))))))))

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
          dispatch (dispatcher/dispatcher runtime {:workspace workspace}
                                                  {[:workspace :workspace/write]
                                                   :recoverable})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "workspace-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create :intent intent}
                                   "workspace-intent")
      (let [receipt (dispatcher/dispatch-intent! dispatch :workspace-intent)
            token (:recovery-token receipt)]
        (is (= "new" (get-in (adapter/inspect! workspace (:external-ref receipt))
                             [:root/content "a.clj"])))
        (is (= receipt (adapter/reconcile! workspace intent)))
        (is (= [:callback :connection :process]
               (recovery/recovery-order
                {:callback #{:connection} :connection #{:process} :process #{}})))
        (is (= :recovered (:status (adapter/recover! workspace token))))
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
           (:root/content (adapter/inspect! restarted root-id))))))

(deftest physical-lease-release-is-intent-receipt-closed
  (let [{:keys [runtime build]} (fixture-runtime)
        boundary (adapter/mock-adapter)
        dispatch (dispatcher/dispatcher runtime {:mock boundary} {})
        token {:recovery/id :physical-release :adapter :mock
               :handler :mock/release :handler/version 1
               :catalog/id (:catalog/id catalog) :fence 0
               :payload {:idempotency-key "physical-resource"}}]
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :physical :lease/type :mock :adapter :mock
                      :external-ref "mock:physical-resource"
                      :recovery-token token
                      :owner-generations #{} :fence 0}}
     "physical-lease")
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
    (let [result (lifecycle/release-generation!
                  runtime dispatch :physical-generation {:physical token}
                  "physical-release")
          state (coordinator/read-kernel-state runtime)
          intent-id (get-in state [:leases :physical :release-intent/id])]
      (is (= #{:physical} (:released result)))
      (is (= :released (get-in state [:leases :physical :state])))
      (is (= :succeeded (get-in state [:intents intent-id :status])))
      (is (get-in state [:leases :physical :release-receipt/id])))))

(deftest generation-release-plan-is-atomic-and-supervisor-resumes-it
  (let [{:keys [runtime journal build]} (fixture-runtime)
        token {:recovery/id :durable-generation-release :adapter :mock
               :handler :mock/release :handler/version 1
               :catalog/id (:catalog/id catalog) :fence 0
               :payload {:idempotency-key "durable-generation-resource"}}
        lease {:lease/id :durable-generation-lease :lease/type :physical
               :adapter :mock :external-ref "mock:durable-generation-resource"
               :recovery-token token :owner-generations #{} :fence 0}]
    (coordinator/submit-command! runtime {:command/type :lease/acquire :lease lease}
                                 "durable-generation-lease")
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
      (coordinator/submit-command!
       runtime {:command/type :generation/release
                :generation/id :durable-release-g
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
    (let [restarted (coordinator/coordinator journal)
          boundary (adapter/mock-adapter)
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:mock boundary} :policies {}})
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

(deftest generation-release-rejects-a-caller-token-substitution-before-append
  (let [{:keys [runtime journal build]} (fixture-runtime)
        token {:recovery/id :pinned :adapter :mock :handler :mock/release
               :handler/version 1 :catalog/id (:catalog/id catalog) :fence 0
               :payload {:idempotency-key "pinned"}}
        forged (assoc-in token [:payload :idempotency-key] "other")
        lease {:lease/id :token-lease :lease/type :physical :adapter :mock
               :external-ref "mock:pinned" :recovery-token token
               :owner-generations #{} :fence 0}]
    (coordinator/submit-command! runtime {:command/type :lease/acquire :lease lease}
                                 "token-lease")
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
    (let [result (lifecycle/release-generation! runtime :dependency-generation
                                                "dependency-release")]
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
      (is (true? (:alive? (adapter/inspect! process (:external-ref receipt)))))
      (is (= :candidate-db (:external-ref db-receipt)))
      (is (= :recovered
             (:status (adapter/recover! database (:recovery-token db-receipt)))))
      (finally
        (is (= :recovered
               (:status (adapter/recover! process (:recovery-token receipt)))))))))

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
          dispatch (dispatcher/dispatcher runtime {:mock boundary}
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
      (lifecycle/stop-process! runtime {:mock boundary} :old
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
          dispatch (dispatcher/dispatcher runtime {:mock boundary}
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
          dispatch (dispatcher/dispatcher runtime {:email email}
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
          dispatch (dispatcher/dispatcher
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
      (let [restarted (coordinator/coordinator journal)
            restarted-dispatch (dispatcher/dispatcher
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
          (adapter/execute! email manual-intent)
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
      (let [restarted (coordinator/coordinator journal)
            dispatch (dispatcher/dispatcher restarted {:mock boundary}
                                                      {[:mock :mock/write] :recoverable})
            receipt (dispatcher/reconcile-intent! dispatch :crash-intent)]
        (is (= :succeeded (:status receipt)))
        (is (= :succeeded (get-in (coordinator/read-kernel-state restarted)
                                  [:intents :crash-intent :status])))
        (is (= 1 (count @(:operations boundary))))))))

(deftest recovery-execution-is-journaled-and-releases-its-borrower
  (let [{:keys [runtime build]} (fixture-runtime)
        mock (adapter/mock-adapter)]
    (stage-and-activate! runtime build :g1 :a1)
    (let [tokens {:callback {:recovery/id :callback :adapter :mock
                             :handler :mock/release
                             :payload {:idempotency-key "callback"}}
                  :connection {:recovery/id :connection :adapter :mock
                               :handler :mock/release
                               :payload {:idempotency-key "connection"}}}
          recovery {:recovery/id :cleanup :generation/id :g1 :activation/id :a1
                    :lease-ids #{:lease/shared}
                    :recovery/graph {:callback #{:connection} :connection #{}}}]
      (is (= [:callback :connection]
             (mapv first (recovery/execute-recovery! runtime {:mock mock}
                                                             recovery tokens))))
      (is (= :completed (get-in (coordinator/read-kernel-state runtime)
                                [:recoveries :cleanup :status])))
      (is (= :released (get-in (coordinator/read-kernel-state runtime)
                               [:borrowers [:recovery :cleanup] :status]))))))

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
            (when (and (= :second (:recovery/id token))
                       (compare-and-set! fail-once? true false))
              (throw (ex-info "transient recovery failure" {})))
            {:status :recovered :recovery/id (:recovery/id token)})
          (inspect! [_ _] nil))]
    (stage-and-activate! runtime build :g1 :a1)
    (let [plan {:recovery/id :resumable :generation/id :g1 :activation/id :a1
                :lease-ids #{:lease/shared}
                :recovery/graph {:first #{:second} :second #{}}}
          tokens {:first {:recovery/id :first :adapter :test
                          :handler :mock/release}
                  :second {:recovery/id :second :adapter :test
                           :handler :mock/release}}]
      (is (thrown? Exception
                   (recovery/execute-recovery! runtime {:test boundary} plan tokens)))
      (is (= :failed (get-in (coordinator/read-kernel-state runtime)
                             [:recoveries :resumable :status])))
      (is (= [[:first {:status :recovered :recovery/id :first}]
              [:second {:status :recovered :recovery/id :second}]]
             (recovery/execute-recovery! runtime {:test boundary} plan tokens)))
      (is (= [:first :second :second] @calls))
      (is (= :completed (get-in (coordinator/read-kernel-state runtime)
                                [:recoveries :resumable :status])))
      (is (= :released (get-in (coordinator/read-kernel-state runtime)
                               [:borrowers [:recovery :resumable] :status]))))))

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
          dispatch (dispatcher/dispatcher runtime {:process boundary}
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
                  runtime {:process boundary} :candidate-transition :candidate
                  {:recovery/id :candidate-cleanup :generation/id :candidate
                   :activation/id :candidate-activation
                   :lease-ids #{:candidate-lease}
                   :recovery/graph {(:recovery/id token) #{}}}
                  {(:recovery/id token) token}
                  :sealed-test-failed "abort-candidate")))
          (is (nil? (adapter/inspect! boundary (:external-ref receipt))))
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
                     {:batch/id (keyword (str "b" n))
                      :request-key (keyword (str "r" n))
                      :expected-offset offset
                      :events [{:event/type :test :event/id (keyword (str "e" n))
                                :event/schema 1 :n n}]
                      :reply n})
        store (journal/file-journal path)]
    (journal/append-batch! store (make-batch 1 0))
    (spit path "corrupt-tail-without-frame" :append true)
    (let [recovered (journal/file-journal path)]
      (is (= 1 (journal/last-offset recovered)))
      (journal/append-batch! recovered (make-batch 2 1))
      (is (= 2 (journal/last-offset (journal/file-journal path))))
      (is (= 1 (:removed (journal/compact-file-journal! recovered 1 (constantly false)))))
      (is (= 2 (journal/last-offset (journal/file-journal path)))))
    (is (= {:event/type :old :event/schema 2 :value 2}
           (journal/migrate-event
            {[:old 1] #(-> % (assoc :event/schema 2) (update :value inc))}
            2 {:event/type :old :event/schema 1 :value 1})))))

(deftest coordinator-applies-event-schema-migrations-during-replay
  (let [log (journal/memory-journal)
        old-event {:event/type :audit/recorded :event/id :old-audit
                   :event/schema 0 :record {:audit/type :migrated}}]
    (journal/append-batch!
     log {:batch/id :old-batch :request-key :old-request :expected-offset 0
          :events [old-event] :reply :ok})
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
    (let [health (future (lifecycle/record-lease-health!
                          runtime :lease/shared :degraded :test "parallel-health"))
          drain (future (lifecycle/drain-generation!
                         runtime :g1 :upgrade "parallel-drain"))]
      @health @drain)
    (let [plan {:recovery/id :parallel-recovery :generation/id :g1
                :activation/id :a1 :lease-ids #{:lease/shared}
                :recovery/graph {:parallel-token #{}}}
          token {:parallel-token {:recovery/id :parallel-token :adapter :mock
                                  :handler :mock/release
                                  :payload {:idempotency-key "parallel"}}}
          cleanup (future (recovery/execute-recovery!
                           runtime {:mock boundary} plan token))
          revoke (future (coordinator/submit-command!
                          runtime {:command/type :generation/revoke
                                   :generation/id :g1 :reason :security}
                          "parallel-revoke"))]
      @cleanup @revoke)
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
      (let [restarted (coordinator/coordinator journal)
            report (supervisor/recover-runtime!
                    {:runtime restarted :adapters {:mock boundary}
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
          dispatch (dispatcher/dispatcher
                    runtime {:process boundary}
                    {[:process :process/start] :ephemeral})]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "kill-grant")
      (let [receipt (lifecycle/start-process! runtime dispatch process intent "kill")
            handle (.get (java.lang.ProcessHandle/of
                          (long (get-in receipt [:result :pid]))))]
        (.destroyForcibly handle)
        (.get (.onExit handle) 5 java.util.concurrent.TimeUnit/SECONDS)
        (let [restarted (coordinator/coordinator journal)
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {:process boundary}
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
        runtime (coordinator/coordinator journal-store)
        request-key "compacted-program"]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register
                                  :program normalized}
                                 request-key)
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "compacted-build")
    (let [checkpoint (coordinator/create-checkpoint! runtime :v03-checkpoint 1 1)
          old-event-ids (:event-tombstones (:state checkpoint))]
      (journal/compact-file-journal! journal-store (:journal/offset (:state checkpoint))
                                     (constantly false))
      (let [reopened (journal/file-journal path)
            restored (coordinator/coordinator reopened checkpoint)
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
              restarted (coordinator/coordinator journal-store)
              boundary (workspace-adapter/workspace-adapter
                        (root/file-root-store
                         (str (java.io.File. directory "roots")))
                        (root/file-blob-store
                         (str (java.io.File. directory "blobs")))
                        (str (java.io.File. directory "workspace-heads")))
              report (supervisor/recover-runtime!
                      {:runtime restarted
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
              restarted (coordinator/coordinator journal-store)
              state-before-recovery (coordinator/read-kernel-state restarted)
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {} :policies {}})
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
        (let [restarted (coordinator/coordinator
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {} :policies {}})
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
                          (coordinator/coordinator journal-store snapshot)
                          (coordinator/coordinator journal-store))
              before (coordinator/read-kernel-state restarted)
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {} :policies {}})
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
        (let [restarted (coordinator/coordinator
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
          (is (empty? (:pending-intent-ids state)))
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
        (let [restarted (coordinator/coordinator
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))) )
              boundary (workspace-adapter/workspace-adapter
                        (root/file-root-store
                         (str (java.io.File. directory "roots")))
                        (root/file-blob-store
                         (str (java.io.File. directory "blobs")))
                        (str (java.io.File. directory "workspace-heads")))
              report (supervisor/recover-runtime!
                      {:runtime restarted :adapters {:workspace boundary}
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
          (is (empty? (:pending-intent-ids state)))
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
    (let [restarted (coordinator/coordinator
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
              restarted (coordinator/coordinator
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
        (let [restarted (coordinator/coordinator
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              boundary (file-database/file-database-adapter
                        (str (java.io.File. directory "database.edn")))
              report (supervisor/recover-runtime!
                      {:runtime restarted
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
    (let [restarted (coordinator/coordinator
                     (journal/file-journal
                      (str (java.io.File. directory "journal.edn"))))
          boundary (file-database/file-database-adapter
                    (str (java.io.File. directory "database.edn")))
          report (supervisor/recover-runtime!
                  {:runtime restarted :adapters {:database-file boundary}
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
        (let [restarted (coordinator/coordinator
                         (journal/file-journal
                          (str (java.io.File. directory "journal.edn"))))
              boundary (file-database/file-database-adapter
                        (str (java.io.File. directory "database.edn")))
              report (supervisor/recover-runtime!
                      {:runtime restarted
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

(deftest v03-fresh-jvm-process-crash-matrix-is-conservative
  (let [manual-points #{:intent/dispatched :adapter/invoking :process/started}]
    (doseq [crash-point [:outbox/commit-begun
                         :intent/dispatched
                         :adapter/invoking
                         :process/started
                         :process/marker-persisted
                         :adapter/returned
                         :receipt/recorded
                         :outbox/result-recorded]]
      (testing (str "process crash at " crash-point)
        (let [directory (.toFile (Files/createTempDirectory
                                  "cordure-process-fresh-jvm"
                                  (make-array FileAttribute 0)))
              child (.start
                     (ProcessBuilder.
                      ^java.util.List
                      ["java" "-cp" (System/getProperty "java.class.path")
                       "clojure.main" "-m"
                       "ca.jhuo.cordure.fresh-jvm-workspace-crash"
                       (.getAbsolutePath directory) (subs (str crash-point) 1)
                       "process"]))]
          (is (.waitFor child 20 java.util.concurrent.TimeUnit/SECONDS))
          (is (= 73 (.exitValue child)))
          (let [restarted (coordinator/coordinator
                           (journal/file-journal
                            (str (java.io.File. directory "journal.edn"))))
                boundary (process-adapter/process-adapter
                          (str (java.io.File. directory "process-markers")))
                report (supervisor/recover-runtime!
                        {:runtime restarted
                         :adapters {:process boundary}
                         :policies {[:process :process/start] :recoverable}})
                state (coordinator/read-kernel-state restarted)
                receipt (some (fn [[_ value]]
                                (when (= :fresh-intent (:intent/id value)) value))
                              (:receipts state))]
            (try
              (if (contains? manual-points crash-point)
                (do
                  (is (= :manual-reconciliation
                         (get-in state [:intents :fresh-intent :status])))
                  (is (= :manual-reconciliation
                         (get-in state [:outbox :fresh-outbox :status])))
                  (is (some #(and (= :intent (:kind %))
                                  (= :fresh-intent (:id %)))
                            (:manual report))))
                (do
                  (is (empty? (:errors report)))
                  (is (= :succeeded
                         (get-in state [:intents :fresh-intent :status])))
                  (is (= :committed
                         (get-in state [:outbox :fresh-outbox :status])))
                  (is (:receipt/id receipt))))
              (is (kernel/valid-state? state))
              (finally
                (if-let [token (:recovery-token receipt)]
                  (adapter/recover! boundary token)
                  (let [pid-file (java.io.File. directory "orphan-process.pid")]
                    (when (.exists pid-file)
                      (let [pid (Long/parseLong (.trim (slurp pid-file)))
                            handle (java.lang.ProcessHandle/of pid)]
                        (when (.isPresent handle)
                          (.destroyForcibly ^java.lang.ProcessHandle (.get handle)))))))))))))))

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
      (is (= receipt (adapter/reconcile! restarted intent)))
      (is (string? (:start-instant identity)))
      (is (= :conflict
             (:status (adapter/recover!
                       restarted
                       (assoc-in token [:payload :process/identity :start-instant]
                                 "1900-01-01T00:00:00Z")))))
      (is (.isAlive (.get (java.lang.ProcessHandle/of
                           (long (:pid identity))))))
      (is (= :recovered (:status (adapter/recover! restarted token))))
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
      (is (pos? (journal/last-offset journal))))))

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
                   :require-progress-contract? true})))))

(deftest v03-production-startup-keeps-progress-gate-on-future-admissions
  (let [{:keys [runtime]}
        (supervisor/start-runtime! {:journal (journal/memory-journal)
                                    :adapters {} :policies {}})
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
      (coordinator/submit-command!
       runtime {:command/type :generation/release
                :generation/id :spawn-release-g
                :deadline 20 :timeout-policy :manual-reconciliation}
       "spawn-release-plan")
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
  (let [{:keys [runtime build]} (fixture-runtime)]
    (stage-and-activate! runtime build :timeout-process-g :timeout-process-a)
    (coordinator/submit-command!
     runtime {:command/type :process/register
              :process {:process/id :timeout-process
                        :generation/id :timeout-process-g
                        :activation/id :timeout-process-a
                        :lease-ids #{:lease/shared} :root-ids #{}
                        :external-ref :still-running
                        :deadline 1 :timeout-policy :cancel}}
     "timeout-process-register")
    (coordinator/submit-command!
     runtime {:command/type :progress/timeout :kind :process
              :id :timeout-process :now 1}
     "timeout-process-fire")
    (let [state (coordinator/read-kernel-state runtime)]
      (is (= :orphaned (get-in state [:processes :timeout-process :status])))
      (is (= :live (get-in state [:borrowers [:process :timeout-process]
                                  :status])))
      (is (seq (kernel/borrowers-of state :lease/shared)))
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
    (is (= receipt (adapter/reconcile! restarted intent)))
    (is (= 42 (adapter/inspect! restarted (:external-ref receipt))))
    (is (= {:schema/version 1 :writer-fence 5 :records {:answer 42}}
           (file-database/logical-state restarted)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (adapter/execute! restarted
                                   (assoc intent :intent/id :stale
                                          :operation/id :stale-op
                                          :idempotency-key "stale" :fence 4))))
    (is (= :recovered
           (:status (adapter/recover! restarted (:recovery-token receipt)))))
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
        runtime (coordinator/coordinator (journal/memory-journal))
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
                    :adapter :mock :owner-generations #{} :fence 0}
                   {:lease/id :inventory-generation-physical
                    :lease/type :physical :adapter :mock
                    :external-ref "mock:inventory-generation-physical"
                    :recovery-token
                    {:recovery/id :inventory-generation-recovery
                     :adapter :mock :handler :mock/release :handler/version 1
                     :catalog/id (:catalog/id catalog) :fence 0
                     :payload {:idempotency-key
                               "inventory-generation-physical"}}
                    :owner-generations #{} :fence 0}]]
      (submit! {:command/type :lease/acquire :lease lease}
               (str "inventory-lease:" (:lease/id lease))))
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
      (let [acquire-intent (intent :inventory-acquire-intent
                                   :inventory-acquire-operation
                                   :mock/create "inventory-acquire")
            acquire-receipt (receipt :inventory-acquire-intent
                                     :inventory-acquire-operation :succeeded
                                     {:external-ref {:mock/id :physical}})]
        (submit! {:command/type :intent/create :intent acquire-intent}
                 "inventory-intent-create")
        (submit! {:command/type :intent/dispatch
                  :intent/id :inventory-acquire-intent}
                 "inventory-intent-dispatch")
        (submit! {:command/type :receipt/record :receipt acquire-receipt}
                 "inventory-receipt")
        (submit! {:command/type :lease/acquire-from-receipt
                  :receipt/id (:receipt/id acquire-receipt)
                  :lease {:lease/id :inventory-physical
                          :lease/type :physical :owner-generations #{}}}
                 "inventory-lease-from-receipt")
        (let [release-intent
              {:intent/id :inventory-release-intent
               :operation/id :inventory-release-operation
               :idempotency-key "inventory-release"
               :payload {:recovery-token
                         {:catalog/id (:catalog/id catalog)
                          :handler :inventory/recover :handler/version 1}}
               :recovery-policy :retain}]
          (submit! {:command/type :lease/plan-release
                    :lease/id :inventory-physical :intent release-intent}
                   "inventory-release-plan")
          (submit! {:command/type :receipt/record
                    :receipt (receipt :inventory-release-intent
                                      :inventory-release-operation :succeeded {})}
                   "inventory-release-receipt")))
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
          (submit! {:command/type :receipt/record :receipt commit-receipt}
                   "inventory-outbox-receipt")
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
            (submit! {:command/type :receipt/record
                      :receipt compensation-receipt}
                     "inventory-compensation-receipt")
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

    (submit! {:command/type :recovery/plan
              :recovery {:recovery/id :inventory-recovery
                         :generation/id :inventory-main
                         :activation/id :inventory-main-activation
                         :lease-ids #{}
                         :recovery/graph {:inventory-step #{}}}}
             "inventory-recovery-plan")
    (submit! {:command/type :recovery/step-result
              :recovery/id :inventory-recovery :token/id :inventory-step
              :status :succeeded :result :ok :attempt 1}
             "inventory-recovery-step")
    (submit! {:command/type :recovery/complete
              :recovery/id :inventory-recovery :result :ok}
             "inventory-recovery-complete")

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
                :expected-root/id nil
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
               "inventory-request-complete"))

    (stage! :inventory-failed-generation :inventory-failed-activation #{}
            "inventory-failed-stage")
    (submit! {:command/type :generation/fail
              :generation/id :inventory-failed-generation :reason :inventory}
             "inventory-generation-fail")
    (submit! {:command/type :generation/release
              :generation/id :inventory-failed-generation}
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
                :release-intents
                {:inventory-generation-physical release-intent}}
               "inventory-release-generation-plan")
      (submit! {:command/type :receipt/record
                :receipt (receipt (:intent/id release-intent)
                                  (:operation/id release-intent)
                                  :succeeded {})}
               "inventory-release-generation-receipt")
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
              :generation/id :inventory-drained-generation}
             "inventory-generation-release-retained")
    (stage! :inventory-revoked-generation :inventory-revoked-activation #{}
            "inventory-revoked-stage")
    (submit! {:command/type :generation/revoke
              :generation/id :inventory-revoked-generation
              :reason :inventory}
             "inventory-generation-revoke")
    (submit! {:command/type :generation/release
              :generation/id :inventory-revoked-generation}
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
  (let [{:keys [seen state]} (exercise-legal-command-inventory!)]
    (is (= kernel/command-types seen)
        (pr-str {:missing (set/difference kernel/command-types seen)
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
              (let [restarted (coordinator/coordinator journal)]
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
            (coordinator/submit-command!
             runtime {:command/type :generation/release :generation/id previous}
             (str "chaos-release-" iteration)))
          (recur (inc iteration) generation-id))))
    (let [state (coordinator/read-kernel-state runtime)]
      (is (kernel/valid-state? state))
      (is (progress/quiescent? state))
      (is (= 1 (count (filter #(not= :released (:generation/status %))
                              (vals (:generations state))))))
      (is (empty? (filter #(= :live (:status %)) (vals (:borrowers state)))))
      (is (empty? (:pending-intent-ids state)))
      (is (= #{(:active-generation state)}
             (set (keys (:lease-owner-index state))))))))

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
         :canonicalizer/version 1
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
    (is (empty? (validation/deployment-evidence-errors evidence)))
    (is (canonical/content-id? :validation-report
                               (:validation/report-id report)))
    (is (= report (validation/assert-deployment-evidence! evidence)))))
