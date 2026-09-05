(ns ca.jhuo.cordure.functional.evaluator-test
  (:require [ca.jhuo.cordure :as cordure]
            [ca.jhuo.cordure.functional.compiler :as compiler]
            [ca.jhuo.cordure.functional.evaluator :as evaluator]
            [clojure.test :refer [deftest is]]))

(defn- error-data [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo exception
      (ex-data exception))))

(deftest run-injects-transitive-dependencies-and-input
  (let [generation
        (compiler/compile-program
         {:components
          {:database {:handler :database :provides #{:database}}
           :repository {:handler :repository
                        :requires {:database :database}
                        :provides #{:repository}}
           :application {:handler :application
                         :requires {:repository :repository}}}
          :entries #{:application}})
        input {:request 7}
        registry
        {:database (fn [{:keys [component/id dependencies input]}]
                     {:id id :deps dependencies :input input})
         :repository (fn [{:keys [dependencies]}]
                       [:repository (:database dependencies)])
         :application (fn [{:keys [dependencies input]}]
                        {:repository (:repository dependencies)
                         :input input})}]
    (is (= {:repository
            [:repository {:id :database :deps {} :input input}]
            :input input}
           (evaluator/run generation registry :application input)))))

(deftest shared-components-run-once-per-run-and-never-cache-between-runs
  (let [calls (volatile! 0)
        generation
        (compiler/compile-program
         {:components
          {:shared {:handler :shared :provides #{:shared}}
           :left {:handler :left :requires {:shared :shared} :provides #{:left}}
           :right {:handler :right :requires {:shared :shared} :provides #{:right}}
           :application {:handler :application
                         :requires {:left :left :right :right}}}
          :entries #{:application}})
        registry
        {:shared (fn [_] (vswap! calls inc))
         :left (fn [{:keys [dependencies]}] [:left (:shared dependencies)])
         :right (fn [{:keys [dependencies]}] [:right (:shared dependencies)])
         :application (fn [{:keys [dependencies]}] dependencies)}]
    (is (= {:left [:left 1] :right [:right 1]}
           (evaluator/run generation registry :application nil)))
    (is (= {:left [:left 2] :right [:right 2]}
           (evaluator/run generation registry :application nil)))
    (is (= 2 @calls))))

(deftest two-local-dependencies-sharing-a-provider-reuse-its-result
  (let [calls (volatile! 0)
        generation
        (compiler/compile-program
         {:components
          {:shared {:handler :shared :provides #{:shared}}
           :application {:handler :application
                         :requires {:first :shared :second :shared}}}
          :entries #{:application}})
        result
        (evaluator/run
         generation
         {:shared (fn [_] (vswap! calls inc))
          :application (fn [{:keys [dependencies]}] dependencies)}
         :application nil)]
    (is (= {:first 1 :second 1} result))
    (is (= 1 @calls))))

(deftest multiple-entries-execute-only-their-plan
  (let [calls (volatile! [])
        generation
        (compiler/compile-program
         {:components {:left {:handler :left}
                       :right {:handler :right}}
          :entries #{:left :right}})
        registry {:left (fn [_] (vswap! calls conj :left))
                  :right (fn [_] (vswap! calls conj :right))}]
    (is (= [:left] (evaluator/run generation registry :left nil)))
    (is (= [:left] @calls))))

(deftest generations-are-fixed-and-program-evolution-is-ordinary-data
  (let [program-v1 {:components {:provider {:handler :v1 :provides #{:value}}
                                 :entry {:handler :entry :requires {:value :value}}}
                    :entries #{:entry}}
        program-v2 (assoc-in program-v1 [:components :provider :handler] :v2)
        old-generation (compiler/compile-program program-v1)
        new-generation (compiler/compile-program program-v2)
        registry {:v1 (constantly :old)
                  :v2 (constantly :new)
                  :entry (fn [{:keys [dependencies]}] (:value dependencies))}]
    (is (= :v1 (get-in program-v1 [:components :provider :handler])))
    (is (= :v1 (get-in old-generation [:components :provider :handler])))
    (is (= :v2 (get-in new-generation [:components :provider :handler])))
    (is (= :old (evaluator/run old-generation registry :entry nil)))
    (is (= :new (evaluator/run new-generation registry :entry nil)))))

(deftest run-error-matrix
  (let [generation
        (compiler/compile-program
         {:components {:provider {:handler :provider :provides #{:value}}
                       :entry {:handler :entry :requires {:value :value}}}
          :entries #{:entry}})]
    (is (= :generation/entry-missing
           (:error/type (error-data #(evaluator/run generation {} :unknown nil)))))
    (is (= :run/handler-missing
           (:error/type (error-data #(evaluator/run generation {} :entry nil)))))
    (is (= {:error/type :run/handler-missing
            :component :provider
            :handler :provider}
           (error-data #(evaluator/run generation {} :entry nil))))
    (is (= {:error/type :run/handler-missing
            :component :provider
            :handler :provider}
           (error-data #(evaluator/run generation 42 :entry nil))))
    (is (= {:error/type :run/handler-not-callable
            :component :provider
            :handler :provider}
           (error-data #(evaluator/run generation {:provider 1} :entry nil))))
    (is (= {:error/type :run/handler-not-pinned
            :component :provider
            :handler :provider}
           (error-data
            #(cordure/run generation
                          {:provider #'clojure.core/identity}
                          :entry nil))))
    (doseq [[generation missing]
            [[(update generation :components dissoc :provider) :component]
             [(update generation :bindings dissoc [:entry :value]) :binding]
             [(update generation :execution-plans dissoc :entry) :plan]
             [(assoc-in generation [:execution-plans :entry] [:entry]) :plan]]]
      (let [data (error-data #(evaluator/run generation {} :entry nil))]
        (is (= :generation/not-closed (:error/type data)))
        (is (= missing (:missing data)))))))

(deftest generation-may-carry-additional-edn-metadata
  (let [generation
        (-> (compiler/compile-program
             {:components {:entry {:handler :entry}}
              :entries #{:entry}})
            (assoc :generation/metadata {:built-by :test :ordinal 4}))]
    (is (= :ok
           (evaluator/run generation {:entry (constantly :ok)} :entry nil)))))

(deftest generation-closure-validates-the-whole-generation
  (let [generation
        (compiler/compile-program
         {:components {:provider {:handler :provider :provides #{:value}}
                       :entry {:handler :entry :requires {:value :value}}
                       :other {:handler :other}}
          :entries #{:entry :other}})
        registry {:provider (constantly 1)
                  :entry (fn [{:keys [dependencies]}] (:value dependencies))
                  :other (constantly :other)}
        cases
        [[(update generation :execution-plans dissoc :other) :plan]
         [(assoc-in generation [:execution-plans :other] #{:other}) :plan]
         [(update generation :dependency-graph dissoc :other) :dependency-graph]
         [(assoc-in generation [:dependency-graph :other] #{}) :dependency-graph]
         [(assoc-in generation [:dependency-graph :extra] []) :dependency-graph]
         [(assoc-in generation [:bindings [:extra :dependency]] :provider) :binding]
         [(assoc-in generation [:components :entry :requires :extra] :value) :binding]
         [(assoc-in generation [:components :provider :provides] #{:other}) :binding]]]
    (doseq [[broken missing] cases]
      (let [data (error-data #(evaluator/run broken registry :entry nil))]
        (is (= :generation/not-closed (:error/type data)))
        (is (= missing (:missing data)))))))

(deftest handler-exceptions-propagate-unchanged
  (let [generation (compiler/compile-program
                    {:components {:entry {:handler :entry}}
                     :entries #{:entry}})
        cause (ex-info "handler failed" {:from :handler})]
    (try
      (evaluator/run generation {:entry (fn [_] (throw cause))} :entry nil)
      (is false "expected handler exception")
      (catch Throwable actual
        (is (identical? cause actual))
        (is (= {:from :handler} (ex-data actual)))))))
