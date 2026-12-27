(ns ca.jhuo.harness.scope-test
  (:require [ca.jhuo.harness.composition :as composition]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.tasks :as tasks]
            [clojure.test :refer [deftest is testing]]))

(defn- plugin [id scope components entries]
  (cond-> {:plugin/id id
           :program {:components components :wiring {} :entries entries}
           :handlers {} :adapters {} :contributions {}}
    (some? scope) (assoc :scope scope)))

(defn- provider [value]
  {:handler value :provides #{:service}})

(defn- consumer [id scope]
  (plugin id scope {id {:handler :handler/read :requires {:service :service}}} #{id}))

(defn- host []
  (-> seed/host
      (assoc-in [:program :components :test/global] (provider :handler/global))
      (assoc :handlers
             {:handler/global (constantly :global)
              :handler/outer (constantly :outer)
              :handler/near (constantly :near)
              :handler/sibling (constantly :sibling)
              :handler/replacement (constantly :replacement)
              :handler/read (fn [{:keys [dependencies service-metadata]}]
                              [(:service dependencies) (:service service-metadata)])})))

(defn- catalog [& plugins]
  (reduce composition/install-plugin (seed/catalog []) plugins))

(defn- error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo exception (ex-data exception))))

(defn- outer []
  (plugin :scope/outer
          {:isolate {:service :realm/shared}
           :inject {:service {:provider :test/outer :defaults {:a 1 :b 1}}}
           :overrides {:service {:b 2}}}
          {:test/outer (provider :handler/outer)} #{}))

(deftest nearest-scope-and-metadata-are-local-to-each-instance
  (let [nearest (plugin :scope/near {:parent :scope/outer}
                        {:test/near (provider :handler/near)} #{})
        sibling (plugin :scope/sibling
                        {:parent :scope/outer
                         :inject {:service {:provider :test/sibling :defaults {:x 1}}}}
                        {:test/sibling (provider :handler/sibling)} #{})
        catalog (catalog (consumer :consumer/inherited {:parent :scope/outer
                                                        :overrides {:service {:c 3}}})
                         (consumer :consumer/nearest {:parent :scope/near})
                         (consumer :consumer/sibling {:parent :scope/sibling})
                         (consumer :consumer/root nil)
                         nearest sibling (outer))
        assembled (composition/assemble (host) catalog)
        bundle (runtime/prepare-harness (host) catalog)]
    (is (= {[:consumer/inherited :service] :test/outer
            [:consumer/nearest :service] :test/near
            [:consumer/sibling :service] :test/sibling
            [:consumer/root :service] :test/global}
           (get-in assembled [:program :wiring])))
    (is (= [:outer {:a 1 :b 2 :c 3}]
           (runtime/run-entry bundle :consumer/inherited nil)))
    (is (= [:near {:b 2}] (runtime/run-entry bundle :consumer/nearest nil)))
    (is (= [:sibling {:b 2 :x 1}] (runtime/run-entry bundle :consumer/sibling nil)))
    (is (= [:global nil] (runtime/run-entry bundle :consumer/root nil)))))

(deftest isolation-drops-only-the-named-service-view-even-with-the-same-label
  (let [host (-> (host)
                 (assoc-in [:program :components :test/other-root]
                           {:handler :handler/global :provides #{:other}})
                 (assoc-in [:handlers :handler/two] :dependencies))
        parent (-> (outer)
                   (assoc-in [:program :components :test/other]
                             {:handler :handler/near :provides #{:other}})
                   (assoc-in [:scope :inject :other :provider] :test/other))
        blocked (consumer :consumer/blocked {:parent :scope/outer
                                             :isolate {:service :realm/shared}})
        rewired (assoc-in blocked [:program :wiring [:consumer/blocked :service]] :test/outer)
        allowed (-> blocked
                    (assoc-in [:scope :inject :service]
                              {:provider :test/outer :defaults {:explicit true}})
                    (assoc-in [:program :components :consumer/blocked]
                              {:handler :handler/two :requires {:first :service :second :other}}))
        wrong-realm (assoc-in allowed [:scope :isolate :service] :realm/separate)]
    (is (= {:error/type :binding/provider-missing
            :consumer :consumer/blocked :dependency :service :interface :service
            :scope :consumer/blocked :isolation/scope :consumer/blocked}
           (error-data #(runtime/prepare-harness host (catalog parent blocked)))))
    (is (= :binding/provider-out-of-scope
           (:error/type (error-data #(runtime/prepare-harness host (catalog parent rewired))))))
    (is (= :binding/provider-out-of-scope
           (:error/type (error-data #(runtime/prepare-harness host (catalog parent wrong-realm))))))
    (is (= {:first :outer :second :near}
           (runtime/run-entry (runtime/prepare-harness host (catalog parent allowed))
                              :consumer/blocked nil)))
    (is (= [:outer {:explicit true}]
           (runtime/run-entry
            (runtime/prepare-harness host
                                     (catalog parent
                                              (assoc-in blocked
                                                        [:scope :inject :service]
                                                        {:provider :test/outer :defaults {:explicit true}})))
            :consumer/blocked nil)))))

(deftest no-fallback-to-a-single-provider-in-a-hidden-scope
  (let [host (update-in (host) [:program :components] dissoc :test/global)
        sibling (consumer :consumer/sibling {})
        named-sibling (assoc-in sibling [:scope :inject :service :provider] :test/outer)]
    (is (= :binding/provider-missing
           (:error/type (error-data #(runtime/prepare-harness host (catalog (outer) sibling))))))
    (is (= :binding/provider-out-of-scope
           (:error/type (error-data #(runtime/prepare-harness host (catalog (outer) named-sibling))))))
    (is (= :binding/provider-missing
           (:error/type (error-data #(runtime/prepare-harness
                                      host (catalog (outer) (consumer :consumer/root nil)))))))))

(deftest sibling-scopes-can-explicitly-share-a-named-service-realm
  (let [provider (outer)
        consumer (consumer :consumer/sibling {:isolate {:service :realm/shared}})
        selected (assoc-in consumer [:scope :inject :service :provider] :test/outer)]
    (is (= :binding/provider-missing
           (:error/type (error-data #(runtime/prepare-harness (host) (catalog provider consumer))))))
    (is (= [:outer nil]
           (runtime/run-entry (runtime/prepare-harness (host) (catalog provider selected))
                              :consumer/sibling nil)))
    (doseq [[provider-label consumer-label] [[:realm/shared :realm/other]
                                            [true true]
                                            [:harness.scope/root :harness.scope/root]]]
      (is (= :binding/provider-out-of-scope
             (:error/type
              (error-data #(runtime/prepare-harness
                            (host) (catalog
                                    (assoc-in provider [:scope :isolate :service] provider-label)
                                    (assoc-in selected [:scope :isolate :service] consumer-label))))))))))

(deftest descendants-inherit-the-view-without-repeating-requires
  (let [child (fn [id scope]
                (plugin id (assoc scope :parent :scope/outer)
                        {id {:handler :handler/read}} #{id}))
        ordinary (child :consumer/ordinary {})
        isolated (child :consumer/isolated {:isolate {:service :realm/shared}})
        rebound (child :consumer/rebound {:isolate {:service :realm/shared}
                                          :inject {:service {:provider :test/outer}}})
        installed (catalog (outer) ordinary isolated rebound)
        bundle (runtime/prepare-harness (host) installed)
        conflicting (assoc-in ordinary [:program :components :consumer/ordinary :requires]
                              {:service :different})]
    (is (= [:outer {:a 1 :b 2}] (runtime/run-entry bundle :consumer/ordinary nil)))
    (is (= [nil nil] (runtime/run-entry bundle :consumer/isolated nil)))
    (is (= [:outer nil] (runtime/run-entry bundle :consumer/rebound nil)))
    (is (= {:service :service}
           (get-in bundle [:runtime :generation :components :consumer/ordinary :requires])))
    (is (= {} (get-in bundle [:runtime :generation :components :consumer/isolated :requires])))
    (is (= :binding/dependency-conflict
           (:error/type
            (error-data #(runtime/prepare-harness (host) (catalog (outer) conflicting))))))))

(deftest a-provider-can-use-another-service-injected-by-an-ancestor
  (let [child (plugin :scope/child {:parent :scope/outer
                                   :inject {:composed {:provider :test/composed}}}
                      {:test/composed {:handler :handler/read :provides #{:composed}}}
                      #{:test/composed})
        bundle (runtime/prepare-harness (host) (catalog (outer) child))]
    (is (= {:service :service}
           (get-in bundle [:runtime :generation :components :test/composed :requires])))
    (is (= [:outer {:a 1 :b 2}] (runtime/run-entry bundle :test/composed nil)))))

(deftest generated-metadata-handlers-are-private-to-component-evaluation
  (let [consumer (consumer :consumer/child {:parent :scope/outer})
        generated-key :harness.scope/metadata-0
        with-hook (assoc-in consumer [:contributions :hook]
                            {:target :harness/hooks :value {:handler generated-key}})
        undeclared (error-data #(runtime/prepare-harness (host) (catalog (outer) with-hook)))
        plain-bundle (runtime/prepare-harness (host) (catalog (outer) consumer))
        declared (constantly :declared)
        declared-hook (assoc-in with-hook [:handlers generated-key] declared)
        valid-bundle (runtime/prepare-harness (host) (catalog (outer) declared-hook))]
    (is (= {:error/type :harness/reference-missing :target :harness/hooks
            :item/id 0 :reference/kind :handler :reference/key generated-key}
           undeclared))
    (is (contains? (get-in plain-bundle [:runtime :handler-registry]) generated-key))
    (is (not (contains? (:handler-registry (runtime/runtime-view plain-bundle)) generated-key)))
    (is (not (contains? (:handlers (tasks/registry plain-bundle)) generated-key)))
    (is (identical? declared (get (:handler-registry (runtime/runtime-view valid-bundle)) generated-key)))
    (is (= [:outer {:a 1 :b 2}] (runtime/run-entry valid-bundle :consumer/child nil)))))

(deftest explicit-selection-and-ordered-metadata-fold-close-a-catalog
  (let [local (-> (consumer :consumer/local
                            {:parent :scope/outer :overrides {:service {:tags [:leaf]}}})
                  (assoc-in [:program :components :test/local-a] (provider :handler/near))
                  (assoc-in [:program :components :test/local-b] (provider :handler/sibling)))
        outer (assoc-in (outer) [:scope :overrides :service] {:tags [:ancestor]})
        inject (assoc-in local [:scope :inject :service]
                         {:provider :test/local-b :defaults {:tags [:inject]}
                          :merge-metadata :handler/merge-tags})
        host (assoc-in (host) [:handlers :handler/merge-tags]
                       (fn [layers] {:tags (into [] (mapcat :tags) layers)}))
        data (error-data #(runtime/prepare-harness host (catalog outer local)))]
    (is (= :binding/provider-ambiguous (:error/type data)))
    (is (= [:test/local-a :test/local-b] (:candidates data)))
    (is (= [:sibling {:tags [:inject :ancestor :leaf]}]
           (runtime/run-entry (runtime/prepare-harness host (catalog outer inject))
                              :consumer/local nil)))
    (is (= :binding/provider-not-total
           (:error/type
            (error-data #(runtime/prepare-harness
                          host (catalog outer (assoc-in inject [:scope :inject :service :provider]
                                                        :test/missing)))))))
    (is (= :harness/reference-missing
           (:error/type
            (error-data #(runtime/prepare-harness
                          host (catalog outer (assoc-in inject [:scope :inject :service :merge-metadata]
                                                        :handler/missing)))))))))

(deftest scope-validation-and-catalog-updates
  (let [outer (outer)
        child (consumer :consumer/child {:parent :scope/outer})
        installed (catalog outer child)
        bundle (runtime/prepare-harness (host) installed)
        replacement (-> outer
                        (assoc-in [:program :components :test/outer :handler] :handler/replacement)
                        (assoc-in [:scope :inject :service :defaults] {:z 3}))
        replaced (composition/replace-plugin installed replacement)
        removed (composition/remove-plugin replaced :scope/outer)
        cycle (composition/replace-plugin installed
                                          (assoc-in outer [:scope :parent] :consumer/child))]
    (is (= :harness/plugin-already-installed
           (:error/type (error-data #(composition/install-plugin installed outer)))))
    (is (= :harness/scope-parent-missing
           (:error/type (error-data #(runtime/prepare-harness (host) removed)))))
    (is (= :harness/scope-cycle
           (:error/type (error-data #(runtime/prepare-harness (host) cycle)))))
    (testing "an old bundle retains the old scoped value and metadata"
      (is (= [:replacement {:z 3 :b 2}]
             (runtime/run-entry (runtime/prepare-harness (host) replaced) :consumer/child nil)))
      (is (= [:outer {:a 1 :b 2}] (runtime/run-entry bundle :consumer/child nil))))
    (doseq [[scope path suffix]
            [[{:unused true} :scope []]
             [{:parent [:scope/outer :scope/outer]} :scope [:parent]]
             [{:isolate {:service nil}} :scope [:isolate :service]]
             [{:inject {:service {:provider :test/outer :stray true}}} :scope [:inject :service]]
             [{:overrides {:service [:not-a-map]}} :scope [:overrides :service]]]]
      (is (= (into [:plugin path] suffix)
             (:path (error-data #(composition/install-plugin
                                  composition/empty-catalog (assoc child :scope scope)))))))))
