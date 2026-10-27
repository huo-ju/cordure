(ns ca.jhuo.cordure.functional.runtime-test
  (:require [ca.jhuo.cordure.functional.refold :as refold]
            [ca.jhuo.cordure.functional.runtime :as runtime]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]))

(def base-program
  {:components
   {:database {:handler :handler/database :provides #{:database}}
    :application {:handler :handler/application
                  :requires {:database :database}}}
   :entries #{:application}})

(def target-specs
  {:routes {:fold :fold/routes}
   :empty {:fold :fold/vector}})

(def contributions
  {:plugin/a
   {:home {:target :routes :value {:key "/" :value :home}}}})

(defn- options [database-handler]
  {:program base-program
   :handler-registry
   {:handler/database database-handler
    :handler/application
    (fn [{:keys [dependencies]}]
      (:database dependencies))}
   :target-specs target-specs
   :fold-registry {:fold/routes refold/unique-map
                   :fold/vector refold/ordered-vector}
   :contributions contributions})

(defn- error-data [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo exception
      (ex-data exception))))

(defn var-handler [_]
  :var-root)

(defn var-fold [{:keys [contributions]}]
  (mapv :value contributions))

(deftest prepare-runtime-builds-the-complete-immutable-bundle
  (let [runtime-options (options (constantly :database-v1))
        bundle (runtime/prepare-runtime runtime-options)]
    (is (= #{:generation :handler-registry :target-specs :fold-registry
             :contributions :root}
           (set (keys bundle))))
    (is (= (:handler-registry runtime-options) (:handler-registry bundle)))
    (is (= target-specs (:target-specs bundle)))
    (is (= contributions (:contributions bundle)))
    (is (= {:routes {"/" :home} :empty []} (:root bundle)))
    (is (= :database-v1
           (runtime/run-runtime bundle :application {:request 1})))))

(deftest prepare-preflights-every-component-without-running-a-handler
  (let [handler-calls (atom 0)
        fold-calls (atom 0)
        program {:components
                 {:a-unused {:handler :handler/unused}
                  :z-entry {:handler :handler/entry}}
                 :entries #{:z-entry}}
        base {:program program
              :handler-registry
              {:handler/entry (fn [_] (swap! handler-calls inc))}
              :target-specs {:target {:fold :fold/capture}}
              :fold-registry
              {:fold/capture
               (fn [{:keys [contributions]}]
                 (swap! fold-calls inc)
                 (mapv :value contributions))}
              :contributions {}}]
    (is (= {:error/type :run/handler-missing
            :component :a-unused
            :handler :handler/unused}
           (error-data #(runtime/prepare-runtime base))))
    (is (= 0 @handler-calls))
    (is (= 0 @fold-calls))
    (let [bundle (runtime/prepare-runtime
                  (assoc-in base [:handler-registry :handler/unused]
                            (fn [_] (swap! handler-calls inc))))]
      (is (= 0 @handler-calls))
      (is (= 1 @fold-calls))
      (is (= {:target []} (:root bundle))))))

(deftest bundle-pins-handler-function-values-across-an-atomic-switch
  (let [same-program {:components {:entry {:handler :handler/same}}
                      :entries #{:entry}}
        base-options {:program same-program
                      :target-specs {:version {:fold :fold/same}}
                      :contributions {}}
        old-bundle
        (runtime/prepare-runtime
         (assoc base-options
                :handler-registry {:handler/same (constantly :old-code)}
                :fold-registry {:fold/same (constantly :old-fold)}))
        new-bundle
        (runtime/prepare-runtime
         (assoc base-options
                :handler-registry {:handler/same (constantly :new-code)}
                :fold-registry {:fold/same (constantly :new-fold)}))
        current-runtime (atom old-bundle)]
    (is (= {:version :old-fold} (:root old-bundle)))
    (is (= {:version :new-fold} (:root new-bundle)))
    (is (= :old-code (runtime/run-runtime @current-runtime :entry nil)))
    (reset! current-runtime new-bundle)
    (is (= :new-code (runtime/run-runtime @current-runtime :entry nil)))
    (is (= :old-code (runtime/run-runtime old-bundle :entry nil)))
    (is (= :new-code (runtime/run-runtime new-bundle :entry nil)))))

(deftest prepare-input-and-handler-errors-are-structured
  (doseq [[input expected]
          [[nil {:error/type :runtime/invalid
                 :path [] :reason :expected-map}]
           [{} {:error/type :runtime/invalid
                :path [:program] :reason :missing-key}]
           [(assoc (options identity) :handler-registry 42)
            {:error/type :runtime/invalid
             :path [:handler-registry] :reason :expected-map}]
           [(assoc (options identity) :fold-registry 42)
            {:error/type :runtime/invalid
             :path [:fold-registry] :reason :expected-map}]]]
    (is (= expected (error-data #(runtime/prepare-runtime input)))))
  (testing "missing and non-callable handlers reuse run diagnostics"
    (is (= {:error/type :run/handler-missing
            :component :database
            :handler :handler/database}
           (error-data
            #(runtime/prepare-runtime
              (assoc (options identity) :handler-registry
                     {:handler/application identity})))))
    (is (= {:error/type :run/handler-not-callable
            :component :database
            :handler :handler/database}
           (error-data
            #(runtime/prepare-runtime
              (assoc-in (options identity)
                        [:handler-registry :handler/database]
                        42)))))))

(deftest direct-vars-are-rejected-because-they-do-not-pin-roots
  (is (= {:error/type :run/handler-not-pinned
          :component :database
          :handler :handler/database}
         (error-data
          #(runtime/prepare-runtime
            (assoc-in (options identity)
                      [:handler-registry :handler/database]
                      #'var-handler)))))
  (is (= {:error/type :refold/handler-not-pinned
          :target :routes
          :fold :fold/routes}
         (error-data
          #(runtime/prepare-runtime
            (assoc-in (options identity)
                      [:fold-registry :fold/routes]
                      #'var-fold))))))

(deftest prepare-preserves-refold-error-contracts
  (let [unknown-contributions
        {:owner {:id {:target :unknown :value 1}}}
        runtime-options (options identity)
        direct-unknown
        (error-data
         #(refold/refold target-specs
                         (:fold-registry runtime-options)
                         unknown-contributions))
        prepared-unknown
        (error-data
         #(runtime/prepare-runtime
           (assoc runtime-options :contributions unknown-contributions)))
        missing-registry (dissoc (:fold-registry runtime-options) :fold/routes)
        direct-missing
        (error-data #(refold/refold target-specs missing-registry contributions))
        prepared-missing
        (error-data
         #(runtime/prepare-runtime
           (assoc runtime-options :fold-registry missing-registry)))]
    (is (= direct-unknown prepared-unknown))
    (is (= :refold/target-missing (:error/type prepared-unknown)))
    (is (= direct-missing prepared-missing))
    (is (= :refold/handler-missing (:error/type prepared-missing)))))

(deftest run-runtime-preserves-evaluator-errors-and-handler-exceptions
  (let [cause (ex-info "runtime handler failed" {:from :runtime-handler})
        bundle (runtime/prepare-runtime (options (fn [_] (throw cause))))]
    (is (= {:error/type :generation/entry-missing :entry :unknown}
           (error-data #(runtime/run-runtime bundle :unknown nil))))
    (is (= {:error/type :run/handler-missing
            :component :application
            :handler :handler/application}
           (error-data
            #(runtime/run-runtime (assoc bundle :handler-registry {})
                                  :application nil))))
    (try
      (runtime/run-runtime bundle :application nil)
      (is false "expected original handler exception")
      (catch Throwable actual
        (is (identical? cause actual))
        (is (= {:from :runtime-handler} (ex-data actual)))))))

(deftest run-runtime-validates-manually-assembled-bundles-without-running-folds
  (let [fold-calls (atom 0)
        runtime-options
        (assoc-in (options (fn [{:keys [input]}] input))
                  [:fold-registry :fold/routes]
                  (fn [{:keys [contributions]}]
                    (swap! fold-calls inc)
                    (into {} (map (comp (juxt :key :value) :value)
                                  contributions))))
        bundle (runtime/prepare-runtime runtime-options)]
    (is (= 1 @fold-calls))
    (is (= :input
           (runtime/run-runtime bundle :application :input)))
    (is (= 1 @fold-calls))
    (is (= {:error/type :runtime/invalid
            :path []
            :reason :bundle-expected-map}
           (error-data #(runtime/run-runtime nil :application nil))))
    (is (= {:error/type :runtime/invalid
            :path [:root]
            :reason :bundle-missing-key}
           (error-data
            #(runtime/run-runtime (dissoc bundle :root) :application nil))))
    (is (= {:error/type :runtime/invalid
            :path [:root]
            :reason :target-key-set-mismatch}
           (error-data
            #(runtime/run-runtime (assoc bundle :root {:wrong :root})
                                  :application nil))))
    (is (= {:error/type :refold/handler-missing
            :target :routes
            :fold :fold/routes}
           (error-data
            #(runtime/run-runtime
              (update bundle :fold-registry dissoc :fold/routes)
              :application nil))))
    (is (= {:error/type :runtime/invalid
            :path [:handler-registry]
            :reason :expected-map}
           (error-data
            #(runtime/run-runtime (assoc bundle :handler-registry 42)
                                  :application nil))))
    (is (= {:error/type :runtime/invalid
            :path [:fold-registry]
            :reason :expected-map}
           (error-data
            #(runtime/run-runtime (assoc bundle :fold-registry 42)
                                  :application nil))))
    (is (= {:error/type :run/handler-not-pinned
            :component :database
            :handler :handler/database}
           (error-data
            #(runtime/run-runtime
              (assoc-in bundle [:handler-registry :handler/database]
                        #'var-handler)
              :application nil))))
    (is (= {:error/type :refold/handler-not-pinned
            :target :routes
            :fold :fold/routes}
           (error-data
            #(runtime/run-runtime
              (assoc-in bundle [:fold-registry :fold/routes] #'var-fold)
              :application nil))))))

(deftest run-runtime-preflights-unreachable-components-in-manual-bundles
  (let [program {:components {:a-unused {:handler :handler/unused}
                              :z-entry {:handler :handler/entry}}
                 :entries #{:z-entry}}
        bundle
        (runtime/prepare-runtime
         {:program program
          :handler-registry {:handler/unused identity
                             :handler/entry identity}
          :target-specs {}
          :fold-registry {}
          :contributions {}})]
    (is (= {:error/type :run/handler-missing
            :component :a-unused
            :handler :handler/unused}
           (error-data
            #(runtime/run-runtime
              (update bundle :handler-registry dissoc :handler/unused)
              :z-entry nil))))))

(deftest runtime-bundle-is-not-an-edn-snapshot
  (let [bundle (runtime/prepare-runtime (options identity))]
    (is (thrown? RuntimeException
                 (edn/read-string (pr-str bundle))))))
