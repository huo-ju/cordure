(ns ca.jhuo.harness.p1-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.composition :as composition]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.runtime :as runtime]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def empty-program {:components {} :wiring {} :entries #{}})

(def host
  {:program
   {:components
    {:harness/runtime-marker
     {:handler :harness/runtime-marker
      :provides #{:harness/runtime-marker}}
     :harness/agent
     {:handler :harness/advance
      :requires {:runtime-marker :harness/runtime-marker}}}
    :wiring {}
    :entries #{:harness/agent}}
   :handlers {:harness/runtime-marker (constantly :captured)
              :harness/advance agent/advance-handler}
   :contributions {}
   :adapters {}})

(defn- fragment
  ([plugin-id]
   (fragment plugin-id {}))
  ([plugin-id overrides]
   (merge {:plugin/id plugin-id
           :program empty-program
           :handlers {}
           :contributions {}
           :adapters {}}
          overrides)))

(defn- install-all [plugins]
  (reduce composition/install-plugin composition/empty-catalog plugins))

(defn- model-plugin [plugin-id adapter-key adapter-fn]
  (fragment
   plugin-id
   {:contributions
    {:model {:target :harness/models
             :value {:key :fake
                     :value {:adapter adapter-key
                             :description "deterministic fake"}}}}
    :adapters {adapter-key adapter-fn}}))

(defn- prompt-plugin [plugin-id text]
  (fragment
   plugin-id
   {:contributions
    {:prompt {:target :harness/prompt-sections :value text}}}))

(defn- final-model [content]
  (fn [_] {:type :final :content content}))

(defn- error-data [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo exception
      (ex-data exception))))

(deftest catalog-operations-install-reorder-replace-remove-and-undo
  (let [a (prompt-plugin :plugin/a "A")
        b (prompt-plugin :plugin/b "B")
        installed (install-all [a b])
        reordered (composition/reorder-plugins installed [:plugin/b :plugin/a])
        replacement (prompt-plugin :plugin/a "A2")
        replaced (composition/replace-plugin reordered replacement)
        removed (composition/remove-plugin replaced :plugin/a)]
    (is (= [:plugin/a :plugin/b] (:order installed)))
    (is (= ["A" "B"]
           (get-in (runtime/prepare-harness host installed)
                   [:runtime :root :harness/prompt-sections])))
    (is (= ["B" "A"]
           (get-in (runtime/prepare-harness host reordered)
                   [:runtime :root :harness/prompt-sections])))
    (is (= ["B" "A2"]
           (get-in (runtime/prepare-harness host replaced)
                   [:runtime :root :harness/prompt-sections])))
    (is (= ["B"]
           (get-in (runtime/prepare-harness host removed)
                   [:runtime :root :harness/prompt-sections])))
    (testing "undo republishes an old ordinary catalog value"
      (is (= ["B" "A2"]
             (get-in (runtime/prepare-harness host replaced)
                     [:runtime :root :harness/prompt-sections]))))))

(deftest local-order-and-identity-tie-breaks-are-stable
  (let [ordered
        (fragment
         :plugin/ordered
         {:contributions
          (array-map
           :z {:target :harness/hooks :order 2
               :value {:handler :hook/id :name :z}}
           :b {:target :harness/hooks :order 1
               :value {:handler :hook/id :name :b}}
           :a {:target :harness/hooks :order 1
               :value {:handler :hook/id :name :a}})
          :handlers {:hook/id identity}})
        bundle (runtime/prepare-harness host (install-all [ordered]))]
    (is (= [:a :b :z]
           (mapv :name (get-in bundle [:runtime :root :harness/hooks]))))))

(deftest unique-map-targets-reject-order-instead-of-ignoring-it
  (let [plugin
        (fragment
         :plugin/ordered-model
         {:contributions
          {:model {:target :harness/models
                   :order 1
                   :value {:key :fake
                           :value {:adapter :adapter/fake}}}}
          :adapters {:adapter/fake (final-model "unused")}})
        data (error-data
              #(composition/install-plugin composition/empty-catalog plugin))]
    (is (= :harness/invalid (:error/type data)))
    (is (= [:plugin :contributions :model :order] (:path data)))
    (is (= :order-not-supported (:reason data)))))

(deftest assembly-is-independent-of-map-insertion-order
  (let [handler (fn [_] :ok)
        adapter (fn [_] {:type :final :content "ok"})
        program-a {:components (array-map
                                :z {:handler :handler/z}
                                :a {:handler :handler/a})
                   :wiring (array-map)
                   :entries #{:z :a}}
        program-b {:components (array-map
                                :a {:handler :handler/a}
                                :z {:handler :handler/z})
                   :wiring (array-map)
                   :entries #{:a :z}}
        contributions-a
        (array-map
         :z {:target :harness/models
             :value {:key :z :value {:adapter :adapter/z}}}
         :a {:target :harness/models
             :value {:key :a :value {:adapter :adapter/z}}})
        contributions-b (into (array-map) (reverse contributions-a))
        one (fragment :plugin/x
                      {:program program-a
                       :handlers (array-map :handler/z handler
                                            :handler/a handler)
                       :contributions contributions-a
                       :adapters {:adapter/z adapter}})
        two (fragment :plugin/x
                      {:program program-b
                       :handlers (array-map :handler/a handler
                                            :handler/z handler)
                       :contributions contributions-b
                       :adapters {:adapter/z adapter}})]
    (is (= (composition/assemble host (install-all [one]))
           (composition/assemble host (install-all [two]))))
    (is (= (runtime/prepare-harness host (install-all [one]))
           (runtime/prepare-harness host (install-all [two]))))))

(deftest composition-collisions-are-structured-and-never-silent
  (doseq [[kind left right]
          [[:program/component
            (fragment :left {:program {:components
                                       {:same {:handler :handler/left}}
                                       :wiring {} :entries #{}}})
            (fragment :right {:program {:components
                                        {:same {:handler :handler/right}}
                                        :wiring {} :entries #{}}})]
           [:handler
            (fragment :left {:handlers {:same identity}})
            (fragment :right {:handlers {:same (constantly nil)}})]
           [:adapter
            (fragment :left {:adapters {:same identity}})
            (fragment :right {:adapters {:same (constantly nil)}})]]]
    (let [data (error-data
                #(composition/assemble host (install-all [left right])))]
      (is (= :harness/conflict (:error/type data)))
      (is (= kind (:kind data)))
      (is (= :same (:key data)))
      (is (= [:left :right] (:owners data)))))
  (let [host-with-wiring
        (assoc-in host [:program :wiring [:harness/agent :dependency]] :left)
        plugin (fragment
                :plugin/wiring
                {:program {:components {} :entries #{}
                           :wiring {[:harness/agent :dependency] :right}}})]
    (is (= :program/wiring
           (:kind (error-data
                   #(composition/assemble host-with-wiring
                                                  (install-all [plugin]))))))))

(deftest catalog-order-must-be-a-complete-explicit-total-order
  (let [catalog (install-all [(fragment :a) (fragment :b)])]
    (doseq [[order reason]
            [[[:a] :must-list-every-plugin-once]
             [[:a :a] :duplicate-plugin-id]
             [[:a :b :c] :must-list-every-plugin-once]]]
      (is (= reason
             (:reason (error-data
                       #(composition/reorder-plugins catalog order))))))))

(deftest catalog-fragment-errors-identify-the-owning-plugin-path
  (let [bad-fragment (assoc-in (fragment :plugin/bad)
                               [:adapters :adapter/bad]
                               42)
        catalog {:plugins {:plugin/bad bad-fragment}
                 :order [:plugin/bad]}
        data (error-data #(composition/assemble host catalog))]
    (is (= :harness/invalid (:error/type data)))
    (is (= [:catalog :plugins :plugin/bad :adapters :adapter/bad]
           (:path data)))
    (is (= :not-callable (:reason data)))))

(deftest prepare-preflights-root-handler-and-adapter-references
  (testing "missing hook handler"
    (let [plugin (fragment
                  :hook
                  {:contributions
                   {:hook {:target :harness/hooks
                           :value {:handler :handler/missing}}}})
          data (error-data
                #(runtime/prepare-harness host (install-all [plugin])))]
      (is (= :harness/reference-missing (:error/type data)))
      (is (= :handler (:reference/kind data)))
      (is (= :handler/missing (:reference/key data)))))
  (testing "missing model and tool adapters"
    (doseq [[target key]
            [[:harness/models :model]
             [:harness/tools "tool"]]]
      (let [plugin (fragment
                    :descriptor
                    {:contributions
                     {:item {:target target
                             :value {:key key
                                     :value {:adapter :adapter/missing}}}}})
            data (error-data
                  #(runtime/prepare-harness host (install-all [plugin])))]
        (is (= :harness/reference-missing (:error/type data)))
        (is (= :adapter (:reference/kind data))))))
  (testing "direct Vars are rejected before publication"
    (let [plugin (fragment :bad {:adapters {:adapter/bad #'identity}})]
      (is (= :var-not-pinned
             (:reason
              (error-data
               #(runtime/prepare-harness host (install-all [plugin])))))))))

(deftest root-unique-target-conflicts-fail-during-candidate-build
  (let [adapter (final-model "unused")
        a (model-plugin :a :adapter/a adapter)
        b (fragment
           :b
           {:contributions
            {:same {:target :harness/models
                    :value {:key :fake
                            :value {:adapter :adapter/b}}}}
            :adapters {:adapter/b adapter}})
        data (error-data
              #(runtime/prepare-harness host (install-all [a b])))]
    (is (= :fold/conflict (:error/type data)))
    (is (= :fake (:key data)))))

(deftest failed-candidate-is-not-published
  (let [good-catalog
        (install-all [(model-plugin :model :adapter/good
                                    (final-model "good"))])
        current (atom (runtime/prepare-harness host good-catalog))
        before @current
        missing-dependency
        (fragment
         :broken
         {:program
          {:components
           {:broken {:handler :handler/broken
                     :requires {:missing :interface/missing}}}
           :wiring {}
           :entries #{}}
          :handlers {:handler/broken identity}})
        bad-catalog (composition/install-plugin good-catalog
                                                missing-dependency)
        collision-catalog
        (composition/install-plugin
         good-catalog
         (fragment
          :collision
          {:program {:components
                     {:harness/agent {:handler :handler/replacement}}
                     :wiring {}
                     :entries #{}}
           :handlers {:handler/replacement identity}}))]
    (is (= :binding/provider-missing
           (:error/type
            (error-data #(runtime/publish! current host bad-catalog)))))
    (is (identical? before @current))
    (is (= :harness/conflict
           (:error/type
            (error-data #(runtime/publish! current host collision-catalog)))))
    (is (identical? before @current))))

(deftest fixed-agent-entry-is-preflighted-before-publication
  (let [catalog
        (install-all [(model-plugin :model :adapter/model
                                    (final-model "good"))])
        bundle (runtime/prepare-harness host catalog)
        active (atom bundle)
        host-without-agent-entry
        (assoc-in host [:program :entries] #{:harness/runtime-marker})
        data (error-data
              #(runtime/publish! active host-without-agent-entry catalog))]
    (is (= {:error/type :harness/entry-missing
            :entry runtime/agent-entry}
           data))
    (is (identical? bundle @active))))

(deftest runtime-view-is-the-minimal-pure-turn-view
  (let [catalog
        (install-all [(model-plugin :model :adapter/model
                                    (final-model "good"))])
        bundle (runtime/prepare-harness host catalog)
        view (runtime/runtime-view bundle)]
    (is (= #{:root :handler-registry} (set (keys view))))
    (is (= (get-in bundle [:runtime :root]) (:root view)))
    (is (= (get-in bundle [:runtime :handler-registry])
           (:handler-registry view)))
    (is (not (contains? view :adapter-registry)))
    (is (not (contains? view :catalog)))
    (is (not (contains? view :generation)))
    (is (not (contains? bundle :root))
        "HarnessBundle has no duplicate Root source of truth")))

(deftest run-entry-injects-root-and-handlers-from-one-bundle
  (let [catalog
        (install-all
         [(model-plugin :model :adapter/model (final-model "ok"))
          (prompt-plugin :prompt "Pinned prompt")])
        bundle (runtime/prepare-harness host catalog)
        transition
        (runtime/run-entry bundle :harness/agent
                           {:state agent/initial-state
                            :event {:event/type :user/message
                                    :content "hello"}})]
    (is (= :model/request
           (get-in transition [:commands 0 :command/type])))
    (is (= "Pinned prompt"
           (get-in transition [:commands 0 :system])))))

(deftest deterministic-fake-driver-completes-model-tool-model-loop
  (let [model-calls (atom 0)
        tool-calls (atom 0)
        generation-calls (atom 0)
        fake-model
        (fn [{:keys [command]}]
          (swap! model-calls inc)
          (if (some #(= :tool (:role %)) (:messages command))
            {:type :final :content "The answer is 5"}
            {:type :tool-call
             :tool "calculator"
             :call/id "call-1"
             :arguments {:a 2 :b 3}}))
        calculator
        (fn [{:keys [command]}]
          (swap! tool-calls inc)
          (let [{:keys [a b]} (:arguments command)] (+ a b)))
        plugins
        [(prompt-plugin :prompt "Use tools when needed.")
         (model-plugin :model :adapter/model fake-model)
         (fragment
          :calculator
          {:contributions
           {:tool {:target :harness/tools
                   :value {:key "calculator"
                           :value {:description "Add two numbers"
                                   :input-schema {:type "object"}
                                   :adapter :adapter/calculator}}}}
           :adapters {:adapter/calculator calculator}})]
        instrumented-host
        (assoc-in host [:handlers :harness/runtime-marker]
                  (fn [_] (swap! generation-calls inc)))
        bundle (runtime/prepare-harness instrumented-host
                                        (install-all plugins))
        result (driver/run-turn!
                bundle agent/initial-state
                {:event/type :user/message :content "What is 2+3?"})]
    (is (= "The answer is 5" (:reply result)))
    (is (= [:model/request :tool/invoke :model/request :turn/complete]
           (mapv :command/type (:commands result))))
    (is (= [:turn/start :user/message :model/requested :model/result
            :tool/requested :tool/result :model/requested :model/result :turn/end]
           (mapv :event/type (:events result))))
    (is (= 2 @model-calls))
    (is (= 1 @tool-calls))
    (is (= 10 @generation-calls)
        "each fact and the initial decision use the captured Generation plan")
    (testing "replay reaches identical state without executing any adapter"
      (is (= (:state result)
             (agent/replay (runtime/runtime-view bundle) (:events result))))
      (is (= 2 @model-calls))
      (is (= 1 @tool-calls))
      (is (= 10 @generation-calls)))))

(deftest hooks-compose-in-plugin-order-and-remain-pure
  (let [hook-plugin
        (fn [id suffix]
          (fragment
           id
           {:handlers
            {(keyword (name id) "hook")
             (fn [command] (update command :system str suffix))}
            :contributions
            {:hook {:target :harness/hooks
                    :value {:handler (keyword (name id) "hook")}}}}))
        catalog
        (install-all
         [(model-plugin :model :adapter/model (final-model "ok"))
          (prompt-plugin :prompt "base")
          (hook-plugin :a "-a")
          (hook-plugin :b "-b")])
        reversed (composition/reorder-plugins
                  catalog [:model :prompt :b :a])
        command (-> (agent/advance
                     (runtime/runtime-view
                      (runtime/prepare-harness host catalog))
                     agent/initial-state
                     {:event/type :user/message :content "x"})
                    :commands first)
        reversed-command (-> (agent/advance
                              (runtime/runtime-view
                               (runtime/prepare-harness host reversed))
                              agent/initial-state
                              {:event/type :user/message :content "x"})
                             :commands first)]
    (is (= "base-a-b" (:system command)))
    (is (= "base-b-a" (:system reversed-command)))))

(deftest a-turn-pins-one-bundle-while-the-next-turn-sees-the-switch
  (let [switch-target (atom nil)
        old-model-calls (atom 0)
        old-tool-calls (atom 0)
        new-model-calls (atom 0)
        old-model
        (fn [{:keys [command]}]
          (swap! old-model-calls inc)
          (if-let [tool-message
                   (last (filter #(= :tool (:role %)) (:messages command)))]
            {:type :final
             :content (if (= "old-tool" (:content tool-message))
                        "old-final"
                        "wrong-tool-version")}
            (do
              (let [{:keys [active new-bundle]} @switch-target]
                (reset! active new-bundle))
              {:type :tool-call
               :tool "versioned-tool"
               :call/id "old-call"
               :arguments {}})))
        old-tool
        (fn [_]
          (swap! old-tool-calls inc)
          "old-tool")
        old-catalog
        (install-all
         [(model-plugin :model :adapter/model old-model)
          (fragment
           :tool
           {:contributions
            {:tool {:target :harness/tools
                    :value {:key "versioned-tool"
                            :value {:adapter :adapter/tool}}}}
            :adapters {:adapter/tool old-tool}})])
        old-bundle
        (runtime/prepare-harness host old-catalog)
        new-model
        (fn [_]
          (swap! new-model-calls inc)
          {:type :final :content "new-final"})
        new-bundle
        (runtime/prepare-harness
         host (install-all [(model-plugin :model :adapter/model new-model)]))
        active (atom old-bundle)]
    (reset! switch-target {:active active :new-bundle new-bundle})
    (is (= "old-final"
           (:reply (driver/run-current-turn!
                    active agent/initial-state
                    {:event/type :user/message :content "first"}))))
    (is (identical? new-bundle @active))
    (is (= 2 @old-model-calls)
        "the second model request still resolves through the old bundle")
    (is (= 1 @old-tool-calls)
        "the tool request after publication still uses the old adapter")
    (is (= 0 @new-model-calls))
    (is (= "new-final"
           (:reply (driver/run-current-turn!
                    active agent/initial-state
                    {:event/type :user/message :content "second"}))))
    (is (= 1 @new-model-calls))))

(deftest replacing-an-adapter-affects-new-bundles-only
  (let [v1 (model-plugin :model :adapter/same (final-model "v1"))
        catalog-v1 (install-all [v1])
        bundle-v1 (runtime/prepare-harness host catalog-v1)
        catalog-v2
        (composition/replace-plugin
         catalog-v1
         (model-plugin :model :adapter/same (final-model "v2")))
        bundle-v2 (runtime/prepare-harness host catalog-v2)]
    (is (= "v1" (:reply (driver/run-turn!
                          bundle-v1 agent/initial-state
                          {:event/type :user/message :content "x"}))))
    (is (= "v2" (:reply (driver/run-turn!
                          bundle-v2 agent/initial-state
                          {:event/type :user/message :content "x"}))))))

(deftest replacing-a-program-fragment-rebuilds-generation-and-handlers
  (let [application-host
        (-> host
            (assoc-in [:program :components :application]
                      {:handler :handler/application
                       :requires {:service :service}})
            (update-in [:program :entries] conj :application)
            (assoc-in [:handlers :handler/application]
                      (fn [{:keys [dependencies]}] (:service dependencies))))
        provider
        (fn [component-id value]
          (fragment
           :plugin/provider
           {:program {:components
                      {component-id {:handler :handler/provider
                                     :provides #{:service}}}
                      :wiring {}
                      :entries #{}}
            :handlers {:handler/provider (constantly value)}}))
        catalog-v1 (install-all [(provider :provider/v1 :v1)])
        bundle-v1 (runtime/prepare-harness application-host catalog-v1)
        catalog-v2
        (composition/replace-plugin catalog-v1 (provider :provider/v2 :v2))
        bundle-v2 (runtime/prepare-harness application-host catalog-v2)
        active (atom bundle-v2)
        removed (composition/remove-plugin catalog-v2 :plugin/provider)]
    (is (= :provider/v1
           (get-in bundle-v1
                   [:runtime :generation :bindings [:application :service]])))
    (is (= :provider/v2
           (get-in bundle-v2
                   [:runtime :generation :bindings [:application :service]])))
    (is (= :v1 (runtime/run-entry bundle-v1 :application nil)))
    (is (= :v2 (runtime/run-entry bundle-v2 :application nil)))
    (testing "removing a required Provider cannot publish a broken candidate"
      (is (= :binding/provider-missing
             (:error/type
              (error-data
               #(runtime/publish! active application-host removed)))))
      (is (identical? bundle-v2 @active)))))

(defspec remove-after-install-restores-the-declarative-catalog 100
  (prop/for-all [suffix gen/string-alphanumeric]
    (let [base (install-all [(fragment :existing)])
          plugin (prompt-plugin :temporary suffix)]
      (= base
         (composition/remove-plugin
          (composition/install-plugin base plugin)
          :temporary)))))

(defspec generated-tool-catalog-changes-keep-old-bundles-closed 100
  (prop/for-all [n (gen/choose 1 10) removed (gen/choose 0 9) value gen/int]
    (let [tool (fn [i version]
                 (fragment (keyword (str "tool-" i))
                           {:contributions {:tool {:target :harness/tools
                                                    :value {:key (str "tool-" i)
                                                            :value {:adapter (keyword (str "adapter-" i))}}}}
                            :adapters {(keyword (str "adapter-" i)) (constantly version)}}))
          catalog (install-all (mapv #(tool % :old) (range n)))
          old (runtime/prepare-harness host catalog)
          gone (mod removed n)
          changed (-> catalog
                      (composition/replace-plugin (tool gone value))
                      (composition/install-plugin (tool n :added)))
          intermediate (runtime/prepare-harness host changed)
          current (runtime/prepare-harness host (composition/remove-plugin changed (keyword (str "tool-" gone))))
          names #(set (keys (get-in % [:runtime :root :harness/tools])))
          closed? #(every? (fn [[_ descriptor]] (contains? (:adapter-registry %) (:adapter descriptor)))
                           (get-in % [:runtime :root :harness/tools]))]
      (and (= (set (map #(str "tool-" %) (range n))) (names old))
           (= (conj (disj (names old) (str "tool-" gone)) (str "tool-" n)) (names current))
           (= :old ((get (:adapter-registry old) (keyword (str "adapter-" gone))) nil))
           (= value ((get (:adapter-registry intermediate) (keyword (str "adapter-" gone))) nil))
           (every? closed? [old intermediate current])))))
