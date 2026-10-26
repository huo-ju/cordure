(ns ca.jhuo.cordure.functional.compiler-test
  (:require [ca.jhuo.cordure.functional.compiler :as compiler]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def three-layer-program
  {:components
   {:database {:handler :database :provides #{:database}}
    :repository {:handler :repository
                 :requires {:database :database}
                 :provides #{:repository}}
    :application {:handler :application
                  :requires {:repository :repository}}}
   :wiring {[:repository :database] :database}
   :entries #{:application}})

(defn- error-data [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo exception
      (ex-data exception))))

(deftest compiles-a-closed-three-layer-generation
  (let [generation (compiler/compile-program three-layer-program)]
    (is (= {[:repository :database] :database
            [:application :repository] :repository}
           (:bindings generation)))
    (is (= {:database []
            :repository [:database]
            :application [:repository]}
           (:dependency-graph generation)))
    (is (= [:database :repository :application]
           (get-in generation [:execution-plans :application])))
    (is (= generation (compiler/compile-program three-layer-program)))
    (is (not-any? fn? (tree-seq coll? seq generation)))))

(deftest explicit-wiring-overrides-ambiguous-inference
  (let [program {:components
                 {:database-a {:handler :a :provides #{:database}}
                  :database-b {:handler :b :provides #{:database}}
                  :application {:handler :app :requires {:db :database}}}
                 :wiring {[:application :db] :database-b}
                 :entries #{:application}}]
    (is (= :database-b
           (get-in (compiler/compile-program program)
                   [:bindings [:application :db]])))))

(deftest each-entry-has-only-its-reachable-plan
  (let [program {:components
                 {:shared {:handler :shared :provides #{:shared}}
                  :left {:handler :left
                         :requires {:shared :shared}}
                  :right-base {:handler :right-base :provides #{:right-base}}
                  :right {:handler :right
                          :requires {:base :right-base}}}
                 :entries #{:left :right}}
        plans (:execution-plans (compiler/compile-program program))]
    (is (= [:shared :left] (:left plans)))
    (is (= [:right-base :right] (:right plans)))))

(deftest program-shape-errors-are-local
  (doseq [[program path reason]
          [[nil [] :expected-map]
           [{:components {} :entries []} [:entries] :expected-set]
           [{:components {} :entries #{}} [:entries] :must-not-be-empty]
           [{:components {} :wiring nil :entries #{:x}}
            [:wiring] :expected-map]
           [{:components {:x {:handler "x"}} :entries #{:x}}
            [:components :x :handler] :handler-must-be-keyword]
           [{:components {:x {:handler :x :extra true}} :entries #{:x}}
            [:components :x] :unknown-keys]
           [{:components {:x {:handler :x}} :entries #{:missing}}
            [:entries :missing] :unknown-entry]]]
    (let [data (error-data #(compiler/compile-program program))]
      (is (= :program/invalid (:error/type data)))
      (is (= path (:path data)))
      (is (= reason (:reason data))))))

(deftest invalid-program-errors-never-retain-host-values
  (doseq [[invalid expected-path expected-reason]
          [[(Object.) [] :expected-map]
           [(fn [] :host-function) [] :expected-map]
           [{:components {:x {:handler (fn [] :host-function)}}
             :entries #{:x}}
            [:components :x :handler] :handler-must-be-keyword]
           [{:components {} :entries #{(Object.)}}
            [:entries] :entries-must-be-keywords]]]
    (let [data (error-data #(compiler/compile-program invalid))]
      (is (= {:error/type :program/invalid
              :path expected-path
              :reason expected-reason}
             data))
      (is (= data (read-string (pr-str data)))))))

(deftest binding-error-matrix
  (testing "missing inferred Provider"
    (is (= {:error/type :binding/provider-missing
            :consumer :app :dependency :db :interface :database}
           (error-data
            #(compiler/compile-program
              {:components {:app {:handler :app :requires {:db :database}}}
               :entries #{:app}})))))
  (testing "ambiguous inferred Provider"
    (let [data (error-data
                #(compiler/compile-program
                  {:components {:a {:handler :a :provides #{:database}}
                                :b {:handler :b :provides #{:database}}
                                :app {:handler :app :requires {:db :database}}}
                   :entries #{:app}}))]
      (is (= :binding/provider-ambiguous (:error/type data)))
      (is (= [:a :b] (:candidates data)))))
  (doseq [[label provider]
          [["missing explicit Provider" :missing]
           ["Provider lacking declared interface" :wrong]]]
    (testing label
      (let [data (error-data
                  #(compiler/compile-program
                    {:components {:wrong {:handler :wrong :provides #{:other}}
                                  :app {:handler :app :requires {:db :database}}}
                     :wiring {[:app :db] provider}
                     :entries #{:app}}))]
        (is (= :binding/provider-not-total (:error/type data)))
        (is (= :app (:consumer data)))
        (is (= :db (:dependency data)))
        (is (= provider (:provider data)))
        (is (= :database (:interface data)))))))

(deftest cycle-errors-carry-a-closed-path
  (doseq [program
          [{:components {:self {:handler :self
                                :requires {:self :self}
                                :provides #{:self}}}
            :entries #{:self}}
           {:components {:a {:handler :a :requires {:b :b} :provides #{:a}}
                         :b {:handler :b :requires {:c :c} :provides #{:b}}
                         :c {:handler :c :requires {:a :a} :provides #{:c}}}
            :entries #{:a}}]]
    (let [data (error-data #(compiler/compile-program program))
          path (:cycle/path data)]
      (is (= :binding/dependency-cycle (:error/type data)))
      (is (= (first path) (last path)))
      (is (<= 2 (count path))))))

(def dag-program-gen
  (gen/bind
   (gen/choose 1 10)
   (fn [node-count]
     (gen/fmap
      (fn [rows]
        (let [ids (mapv #(keyword (str "component-" %)) (range node-count))]
          {:components
           (into {}
                 (map-indexed
                  (fn [index id]
                    [id {:handler (keyword (str "handler-" index))
                         :provides #{(keyword (str "interface-" index))}
                         :requires
                         (into {}
                               (keep-indexed
                                (fn [provider-index include?]
                                  (when include?
                                    [(keyword (str "dependency-" provider-index))
                                     (keyword (str "interface-" provider-index))]))
                                (nth rows index)))}])
                  ids))
           :entries (set ids)}))
      (apply gen/tuple
             (map (fn [index] (gen/vector gen/boolean index))
                  (range node-count)))))))

(defn- independently-reachable [program entry]
  (let [components (:components program)
        interface-provider
        (into {}
              (mapcat (fn [[component-id {:keys [provides]}]]
                        (map #(vector % component-id) provides)))
              components)]
    (loop [pending [entry]
           reachable #{}]
      (if-let [component-id (peek pending)]
        (if (contains? reachable component-id)
          (recur (pop pending) reachable)
          (let [providers
                (map interface-provider
                     (vals (get-in components [component-id :requires])))]
            (recur (into (pop pending) providers)
                   (conj reachable component-id))))
        reachable))))

(defspec random-dag-plans-are-closed-and-provider-first 100
  (prop/for-all [program dag-program-gen]
    (let [{:keys [components bindings execution-plans]}
          (compiler/compile-program program)]
      (every?
       (fn [[entry plan]]
         (let [positions (zipmap plan (range))]
           (and (= entry (peek plan))
                (= (count plan) (count (set plan)))
                (= (independently-reachable program entry) (set plan))
                (every?
                 (fn [consumer]
                   (every?
                    (fn [dependency]
                      (let [provider (get bindings [consumer dependency])]
                        (and (contains? positions provider)
                             (< (get positions provider) (get positions consumer)))))
                    (keys (get-in components [consumer :requires]))))
                 plan))))
       execution-plans))))
