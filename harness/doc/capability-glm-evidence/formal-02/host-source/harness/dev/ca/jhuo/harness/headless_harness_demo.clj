(ns ca.jhuo.harness.headless-harness-demo
  "Runnable P1 dynamic Headless Harness demonstration."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.composition :as composition]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.runtime :as runtime]))

(def empty-program {:components {} :wiring {} :entries #{}})

(def host
  {:program {:components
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

(defn- fragment [plugin-id contributions adapters]
  {:plugin/id plugin-id
   :program empty-program
   :handlers {}
   :contributions contributions
   :adapters adapters})

(def prompt-a
  (fragment :prompt/a
            {:prompt {:target :harness/prompt-sections
                      :value "You are concise."}}
            {}))

(def prompt-b
  (fragment :prompt/b
            {:prompt {:target :harness/prompt-sections
                      :value "Use the calculator for arithmetic."}}
            {}))

(def calculator
  (fragment
   :tool/calculator
   {:tool {:target :harness/tools
           :value {:key "calculator"
                   :value {:description "Add two numbers"
                           :input-schema {:type "object"
                                          :required ["a" "b"]}
                           :adapter :adapter/calculator}}}}
   {:adapter/calculator
    (fn [{:keys [command]}]
      (let [{:keys [a b]} (:arguments command)] (+ a b)))}))

(defn- fake-model [prefix]
  (fn [{:keys [command]}]
    (if-let [tool-message (last (filter #(= :tool (:role %))
                                        (:messages command)))]
      {:type :final
       :content (str prefix (:content tool-message))}
      {:type :tool-call
       :tool "calculator"
       :call/id "demo-call"
       :arguments {:a 2 :b 3}})))

(defn model-plugin [prefix]
  (fragment
   :model/fake
   {:model {:target :harness/models
            :value {:key :fake
                    :value {:description "Deterministic fake model"
                            :adapter :adapter/fake-model}}}}
   {:adapter/fake-model (fake-model prefix)}))

(defn- prompts [bundle]
  (get-in bundle [:runtime :root :harness/prompt-sections]))

(defn -main [& _]
  (let [installed (-> composition/empty-catalog
                      (composition/install-plugin prompt-a)
                      (composition/install-plugin prompt-b)
                      (composition/install-plugin calculator)
                      (composition/install-plugin (model-plugin "answer: ")))
        reordered (composition/reorder-plugins
                   installed
                   [:prompt/b :prompt/a :tool/calculator :model/fake])
        replaced (composition/replace-plugin reordered
                                             (model-plugin "replacement: "))
        removed (composition/remove-plugin replaced :prompt/a)
        installed-bundle (runtime/prepare-harness host installed)
        reordered-bundle (runtime/prepare-harness host reordered)
        replaced-bundle (runtime/prepare-harness host replaced)
        removed-bundle (runtime/prepare-harness host removed)
        undo-bundle (runtime/prepare-harness host replaced)
        active (atom installed-bundle)]
    (println "installed prompts:" (prompts @active))
    (reset! active reordered-bundle)
    (println "reordered prompts:" (prompts @active))
    (reset! active replaced-bundle)
    (println "replaced reply:"
             (:reply (driver/run-current-turn!
                      active agent/initial-state
                      {:event/type :user/message :content "What is 2+3?"})))
    (reset! active removed-bundle)
    (println "after remove:" (prompts @active))
    (reset! active undo-bundle)
    (println "after undo:" (prompts @active))))
