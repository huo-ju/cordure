(ns ca.jhuo.cordure.module-runtime-test
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.program :as program]
            [clojure.test :refer [deftest is testing]]))

(defn ^{:cordure/schema-id :fixture.echo.command/v1}
  echo-command-schema? [value]
  (and (map? value) (= #{:message} (set (keys value)))
       (string? (:message value))))

(defn ^{:cordure/schema-id :fixture.echo.state/v1}
  echo-state-schema? [value]
  (and (map? value) (= #{:messages} (set (keys value)))
       (vector? (:messages value))
       (every? string? (:messages value))))

(defn ^{:cordure/schema-id :fixture.echo.event/v1}
  echo-event-schema? [value]
  (echo-command-schema? value))

(defn ^{:cordure/schema-id :fixture.echo.reply/v1}
  echo-reply-schema? [value]
  (and (map? value) (= #{:accepted?} (set (keys value)))
       (boolean? (:accepted? value))))

(defn ^{:cordure/schema-id :fixture.quota.command/v1}
  quota-command-schema? [value]
  (and (map? value) (= #{:units} (set (keys value)))
       (pos-int? (:units value))))

(defn ^{:cordure/schema-id :fixture.quota.state/v1}
  quota-state-schema? [value]
  (and (map? value) (= #{:remaining} (set (keys value)))
       (nat-int? (:remaining value))))

(defn ^{:cordure/schema-id :fixture.quota.event/v1}
  quota-event-schema? [value]
  (quota-command-schema? value))

(defn ^{:cordure/schema-id :fixture.quota.reply/v1}
  quota-reply-schema? [value]
  (and (map? value) (= #{:remaining} (set (keys value)))
       (nat-int? (:remaining value))))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/echo-decide
        :cordure/registry-version 1}
  echo-decide [_local-state _authority-view command]
  {:module/events [{:module/event-type :echo/recorded
                    :module/payload (:module/payload command)}]
   :kernel/requests [{:request/type :kernel/intent-request
                      :correlation/key :echo-1
                      :payload {:operation :fixture/echo}}]
   :reply {:accepted? true}})

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/echo-evolve
        :cordure/registry-version 1}
  echo-evolve [local-state event]
  (update local-state :messages conj (get-in event [:module/payload :message])))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/quota-decide
        :cordure/registry-version 1}
  quota-decide [local-state _authority-view command]
  (let [units (get-in command [:module/payload :units])]
    {:module/events [{:module/event-type :quota/reserved
                      :module/payload {:units units}}]
     :kernel/requests []
     :reply {:remaining (- (:remaining local-state) units)}}))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/quota-evolve
        :cordure/registry-version 1}
  quota-evolve [local-state event]
  (update local-state :remaining - (get-in event [:module/payload :units])))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/invariants
        :cordure/registry-version 1}
  fixture-invariants [local-state _authority-view]
  (cond-> []
    (and (contains? local-state :remaining) (neg? (:remaining local-state)))
    (conj {:invariant :fixture/negative-quota})))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/obligations
        :cordure/registry-version 1}
  fixture-obligations [_local-state _authority-view] [])

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/observable
        :cordure/registry-version 1}
  fixture-observable [local-state _authority-view] local-state)

(def nondeterministic-counter (atom 0))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/nondeterministic
        :cordure/registry-version 1}
  nondeterministic-decide [_ _ _]
  {:module/events [] :kernel/requests []
   :reply {:accepted? (odd? (swap! nondeterministic-counter inc))}})

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/core-state
        :cordure/registry-version 1}
  core-state-evolve [_ _]
  {:kernel/root :forged :journal/offset 0 :generations {}})

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.module-runtime-test/core-event
        :cordure/registry-version 1}
  core-event-decide [_ _ _]
  {:module/events [{:event/type :intent/created
                    :module/event-type :echo/recorded
                    :module/payload {:message "forged"}}]
   :kernel/requests [] :reply {:accepted? true}})

(defn descriptor [registry-key]
  {:registry/key registry-key :registry/version 1})

(def common-handlers
  {:invariants (descriptor
                'ca.jhuo.cordure.module-runtime-test/invariants)
   :obligations (descriptor
                 'ca.jhuo.cordure.module-runtime-test/obligations)
   :observable (descriptor
                'ca.jhuo.cordure.module-runtime-test/observable)})

(def echo-spec
  (module-runtime/with-module-spec-id
   {:module-spec/schema 3 :module/id :echo :module/version 1
    :state-schema :fixture.echo.state/v1 :initial-state {:messages []}
    :command-schemas {:echo/send :fixture.echo.command/v1}
    :reply-schemas {:echo/send :fixture.echo.reply/v1}
    :control-schemas {}
    :control-reply-schemas {}
    :event-schemas {:echo/recorded :fixture.echo.event/v1}
    :subscriptions #{} :capabilities #{:kernel/intent-request}
    :handlers (merge common-handlers
                     {:decide (descriptor
                               'ca.jhuo.cordure.module-runtime-test/echo-decide)
                      :evolve (descriptor
                               'ca.jhuo.cordure.module-runtime-test/echo-evolve)})
    :migrations {}}))

(def quota-spec
  (module-runtime/with-module-spec-id
   {:module-spec/schema 3 :module/id :quota :module/version 1
    :state-schema :fixture.quota.state/v1 :initial-state {:remaining 10}
    :command-schemas {:quota/reserve :fixture.quota.command/v1}
    :reply-schemas {:quota/reserve :fixture.quota.reply/v1}
    :control-schemas {}
    :control-reply-schemas {}
    :event-schemas {:quota/reserved :fixture.quota.event/v1}
    :subscriptions #{:generation/revoked} :capabilities #{}
    :handlers (merge common-handlers
                     {:decide (descriptor
                               'ca.jhuo.cordure.module-runtime-test/quota-decide)
                      :evolve (descriptor
                               'ca.jhuo.cordure.module-runtime-test/quota-evolve)})
    :migrations {}}))

(def registry
  (module-runtime/host-registry
   {:handlers [#'echo-decide #'echo-evolve #'quota-decide #'quota-evolve
               #'fixture-invariants #'fixture-obligations #'fixture-observable
               #'nondeterministic-decide #'core-state-evolve
               #'core-event-decide]
    :schemas {:fixture.echo.command/v1 #'echo-command-schema?
              :fixture.echo.state/v1 #'echo-state-schema?
              :fixture.echo.event/v1 #'echo-event-schema?
              :fixture.echo.reply/v1 #'echo-reply-schema?
              :fixture.quota.command/v1 #'quota-command-schema?
              :fixture.quota.state/v1 #'quota-state-schema?
              :fixture.quota.event/v1 #'quota-event-schema?
              :fixture.quota.reply/v1 #'quota-reply-schema?}}))

(def empty-module-catalog
  (let [semantic {:compiler/version 1 :symbols {} :candidate-policies {}
                  :adapter-contracts {} :recovery-handlers {}
                  :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(defn error-type [f]
  (:error/type
   (ex-data
    (try (f) nil (catch clojure.lang.ExceptionInfo error error)))))

(defn echo-record []
  (let [preimage {:module/spec-id (:module/spec-id echo-spec)
                  :catalog/id (:catalog/id empty-module-catalog)
                  :catalog-runtime/id
                  "catalog-runtime:sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                  :generation/id :g1 :activation/id :a1
                  :module/instance-key :primary}]
    (merge preimage
           {:module/instance-id (module-runtime/module-instance-id preimage)
            :module/id :echo :module/version 1 :grant/id :grant-1
            :fence 7 :module/status :active
            :module/state (:initial-state echo-spec)})))

(deftest catalog-without-modules-uses-current-artifact-and-empty-inventory
  (let [artifact (catalog-runtime/runtime-artifact empty-module-catalog)
        form {:definitions {} :wiring {} :resources {} :policies {}}
        normalized (program/normalize-program empty-module-catalog form)
        build (program/build-artifact
               empty-module-catalog (program/validate-ir empty-module-catalog normalized)
               :sci)]
    (is (= catalog-runtime/artifact-version
           (:catalog-runtime/version artifact)))
    (is (= {} (:module-specs artifact)))
    (is (= artifact (:catalog-runtime build)))
    (is (= artifact (catalog-runtime/assert-runtime-artifact! artifact)))
    (is (= :catalog/module-specs
           (error-type
            #(catalog-runtime/runtime-artifact
              (dissoc empty-module-catalog :module-specs)))))))

(deftest catalog-with-modules-produces-strict-artifact-v2
  (let [semantic (assoc (dissoc empty-module-catalog :catalog/id)
                        :module-specs [quota-spec echo-spec])
        catalog (assoc semantic :catalog/id
                       (canonical/content-id :catalog semantic))
        artifact (catalog-runtime/runtime-artifact catalog)]
    (is (= 2 (:catalog-runtime/version artifact)))
    (is (= #{(:module/spec-id echo-spec) (:module/spec-id quota-spec)}
           (set (keys (:module-specs artifact)))))
    (is (= artifact (catalog-runtime/assert-runtime-artifact! artifact)))
    (is (= :catalog/runtime-artifact-grammar
           (error-type
            #(catalog-runtime/assert-runtime-artifact!
              (canonical/with-content-id
               :catalog-runtime :catalog-runtime/id
               (assoc (dissoc artifact :catalog-runtime/id)
                      :extra/key :forged))))))))

(deftest two-inert-fixtures-share-the-same-host-contract
  (let [authority {:generation/id :g1 :fence 7}
        host (module-runtime/inert-host registry [echo-spec quota-spec])
        echo-decision
        (module-runtime/invoke-decision
         registry echo-spec (:initial-state echo-spec) authority
         {:module/command-type :echo/send
          :module/payload {:message "hello"}})
        echo-state (module-runtime/evolve-local
                    registry echo-spec (:initial-state echo-spec)
                    (first (:module/events echo-decision)))
        quota-decision
        (module-runtime/invoke-decision
         registry quota-spec (:initial-state quota-spec) authority
         {:module/command-type :quota/reserve
          :module/payload {:units 3}})
        quota-state (module-runtime/evolve-local
                     registry quota-spec (:initial-state quota-spec)
                     (first (:module/events quota-decision)))]
    (is (= {:accepted? true} (:reply echo-decision)))
    (is (= {:messages ["hello"]} echo-state))
    (is (= {:remaining 7} (:reply quota-decision)))
    (is (= {:remaining 7} quota-state))
    (is (= {} (:control-schemas echo-spec)))
    (is (= {} (:control-schemas quota-spec)))
    (is (= echo-spec
           (module-runtime/resolve-module-spec
            host (select-keys echo-spec
                              [:module/id :module/version :module/spec-id]))))
    (is (= [] (module-runtime/invoke-projection
               registry quota-spec :invariants quota-state authority)))
    (is (canonical/content-id? :module-instance
                               (module-runtime/module-instance-id
                                {:module/spec-id (:module/spec-id echo-spec)
                                 :catalog/id (:catalog/id empty-module-catalog)
                                 :catalog-runtime/id
                                 "catalog-runtime:sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                 :generation/id :g1 :activation/id :a1
                                 :module/instance-key :primary})))))

(deftest installed-host-is-the-only-durable-call-shape
  (let [host (module-runtime/inert-host registry [echo-spec quota-spec])
        ref (select-keys echo-spec module-runtime/module-ref-keys)
        command {:module/command-type :echo/send
                 :module/payload {:message "installed"}}
        decision (module-runtime/decide-installed
                  host ref (:initial-state echo-spec) {:fence 7} command)
        evolved (module-runtime/evolve-installed
                 host ref (:initial-state echo-spec)
                 (first (:module/events decision)))
        record (assoc (echo-record) :module/state evolved)]
    (is (= {:accepted? true} (:reply decision)))
    (is (= {:messages ["installed"]} evolved))
    (is (= evolved
           (module-runtime/project-installed
            host ref :observable evolved {:fence 7})))
    (is (= record (module-runtime/assert-installed-record! host record)))
    (doseq [bad-ref [(assoc ref :module/version 2)
                     (assoc ref :module/spec-id
                            "module-spec:sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")]]
      (is (= :module/spec-missing
             (error-type #(module-runtime/decide-installed
                           host bad-ref (:initial-state echo-spec) {}
                           command)))))
    (is (= :module/record-grammar
           (error-type #(module-runtime/assert-module-record!
                         (assoc record :extra/key true)))))
    (is (= :module/spec-missing
           (error-type #(module-runtime/assert-installed-record!
                         host (assoc record :module/version 2)))))))

(deftest module-contract-mutation-matrix-fails-closed
  (testing "unknown operation, payload drift, extra keys and non-EDN fail"
    (doseq [[expected command]
            [[:module/command-unknown
              {:module/command-type :echo/unknown :module/payload {}}]
             [:module/schema-invalid
              {:module/command-type :echo/send :module/payload {:message 7}}]
             [:module/command-grammar
              {:module/command-type :echo/send
               :module/payload {:message "x"} :extra/key true}]
             [:kernel/non-strict-edn
              {:module/command-type :echo/send :module/payload (atom {})}]]]
      (is (= expected
             (error-type #(module-runtime/invoke-decision
                           registry echo-spec (:initial-state echo-spec) {}
                           command))))))
  (testing "spec identity, handler version and capability are closed"
    (is (= :module/spec-invalid
           (error-type #(module-runtime/assert-module-spec!
                         (assoc echo-spec :module/version 2)))))
    (is (= :module/handler-missing
           (error-type
            #(module-runtime/invoke-decision
              registry
              (module-runtime/with-module-spec-id
               (assoc-in echo-spec [:handlers :decide :registry/version] 2))
              (:initial-state echo-spec) {}
              {:module/command-type :echo/send
               :module/payload {:message "x"}}))))
    (let [undeclared-spec (module-runtime/with-module-spec-id
                          (assoc echo-spec :capabilities #{}))]
      (is (= :module/capability-undeclared
             (error-type #(module-runtime/invoke-decision
                           registry undeclared-spec (:initial-state echo-spec) {}
                           {:module/command-type :echo/send
                            :module/payload {:message "x"}})))))
    (let [host (module-runtime/inert-host registry [echo-spec quota-spec])]
      (doseq [module-ref [(assoc (select-keys echo-spec
                                             [:module/id :module/version
                                              :module/spec-id])
                                 :module/id :unknown)
                           (assoc (select-keys echo-spec
                                              [:module/id :module/version
                                               :module/spec-id])
                                  :module/version 2)
                           (assoc (select-keys echo-spec
                                              [:module/id :module/version
                                               :module/spec-id])
                                  :module/spec-id
                                  "module-spec:sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")]]
        (is (= :module/spec-missing
               (error-type #(module-runtime/resolve-module-spec
                             host module-ref))))))
    (is (= :module/registry-handler-metadata
           (error-type #(module-runtime/host-registry
                         {:handlers [#'echo-command-schema?]
                          :schemas {}}))))
    (is (= :module/registry-duplicate
           (error-type #(module-runtime/host-registry
                         {:handlers [#'echo-decide #'echo-decide]
                          :schemas {}}))))
    (is (= :module/registry-schema-metadata
           (error-type #(module-runtime/host-registry
                         {:handlers []
                          :schemas {:fixture.wrong/v1
                                    #'echo-command-schema?}})))))
  (testing "non-determinism and complete State return are rejected"
    (reset! nondeterministic-counter 0)
    (let [nondeterministic-spec
          (module-runtime/with-module-spec-id
           (assoc-in echo-spec [:handlers :decide]
                     (descriptor
                      'ca.jhuo.cordure.module-runtime-test/nondeterministic)))
          core-state-spec
          (module-runtime/with-module-spec-id
           (assoc-in echo-spec [:handlers :evolve]
                     (descriptor
                      'ca.jhuo.cordure.module-runtime-test/core-state)))
          core-event-spec
          (module-runtime/with-module-spec-id
           (assoc-in echo-spec [:handlers :decide]
                     (descriptor
                      'ca.jhuo.cordure.module-runtime-test/core-event)))]
      (is (=
           :module/non-deterministic
           (error-type
            #(module-runtime/invoke-decision
              registry nondeterministic-spec (:initial-state echo-spec) {}
              {:module/command-type :echo/send
               :module/payload {:message "x"}}))))
      (is (=
           :module/core-state-returned
           (error-type
            #(module-runtime/evolve-local
              registry core-state-spec (:initial-state echo-spec)
              {:module/event-type :echo/recorded
               :module/payload {:message "x"}}))))
      (is (=
           :module/event-grammar
           (error-type
            #(module-runtime/invoke-decision
              registry core-event-spec (:initial-state echo-spec) {}
              {:module/command-type :echo/send
               :module/payload {:message "x"}})))))))
