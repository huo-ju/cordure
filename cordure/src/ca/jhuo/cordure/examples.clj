(ns ca.jhuo.cordure.examples
  "Executable v0.4 examples built only from immutable values and explicit registries."
  (:require [ca.jhuo.cordure :as cordure]
            [ca.jhuo.cordure.functional.refold :as folds]))

(def minimal-program
  {:components {:hello {:handler :handlers/hello}}
   :entries #{:hello}})

(def minimal-handler-registry
  {:handlers/hello
   (fn [{:keys [input]}]
     (str "Hello, " (:name input) "!"))})

(defn run-minimal-example [input]
  (cordure/run (cordure/compile-program minimal-program)
               minimal-handler-registry
               :hello
               input))

(def shared-program
  {:components
   {:shared {:handler :handlers/shared :provides #{:shared}}
    :left {:handler :handlers/left
           :requires {:shared :shared}
           :provides #{:left}}
    :right {:handler :handlers/right
            :requires {:shared :shared}
            :provides #{:right}}
    :application {:handler :handlers/shared-application
                  :requires {:left :left :right :right}}}
   :entries #{:application}})

(defn run-shared-example [shared-handler input]
  (cordure/run
   (cordure/compile-program shared-program)
   {:handlers/shared shared-handler
    :handlers/left
    (fn [{:keys [dependencies]}]
      [:left (:shared dependencies)])
    :handlers/right
    (fn [{:keys [dependencies]}]
      [:right (:shared dependencies)])
    :handlers/shared-application
    (fn [{:keys [dependencies]}] dependencies)}
   :application
   input))

(def program-v1
  {:components
   {:database {:handler :handlers/database-v1
               :provides #{:database}}
    :repository {:handler :handlers/repository
                 :requires {:database :database}
                 :provides #{:repository}}
    :application {:handler :handlers/application
                  :requires {:repository :repository}}
    :health {:handler :handlers/health
             :requires {:database :database}}}
   :wiring {[:repository :database] :database
            [:application :repository] :repository}
   :entries #{:application :health}})

(def program-v2
  (assoc-in program-v1
            [:components :database :handler]
            :handlers/database-v2))

(def handler-registry
  {:handlers/database-v1
   (fn [{:keys [input]}]
     {:database/version 1 :request input})

   :handlers/database-v2
   (fn [{:keys [input]}]
     {:database/version 2 :request input})

   :handlers/repository
   (fn [{:keys [dependencies]}]
     {:repository/database (:database dependencies)})

   :handlers/application
   (fn [{:keys [dependencies]}]
     {:application/repository (:repository dependencies)})

   :handlers/health
   (fn [{:keys [dependencies]}]
     {:healthy? true
      :database/version (get-in dependencies [:database :database/version])})})

(def target-specs
  {:routes {:fold :fold/unique-map}
   :hooks {:fold :fold/ordered-vector}
   :empty {:fold :fold/ordered-vector}})

(def fold-registry
  {:fold/unique-map folds/unique-map
   :fold/ordered-vector folds/ordered-vector})

(def contributions
  {:plugin/a
   {:route/home {:target :routes
                 :value {:key "/" :value :home}}
    :hook/start {:target :hooks :value :start-a}}
   :plugin/b
   {:route/admin {:target :routes
                  :value {:key "/admin" :value :admin}}
    :hook/start {:target :hooks :value :start-b}}})

(def capture-target-specs
  {:items {:fold :fold/capture}})

(def capture-contributions
  {:plugin/b {:second {:target :items :value :b}}
   :plugin/a {:first {:target :items :value :a}}})

(defn capture-fold [{:keys [target contributions]}]
  {:target target
   :identities
   (mapv (fn [{:keys [owner contribution/id]}] [owner id]) contributions)
   :values (mapv :value contributions)})

(def capture-fold-registry
  {:fold/capture capture-fold})

(defn run-capture-fold-example []
  (cordure/refold capture-target-specs
                  capture-fold-registry
                  capture-contributions))

(def runtime-program
  (assoc-in program-v1
            [:components :database :handler]
            :handlers/database))

(def runtime-handler-registry-v1
  (-> handler-registry
      (dissoc :handlers/database-v1 :handlers/database-v2)
      (assoc :handlers/database (:handlers/database-v1 handler-registry))))

(def runtime-handler-registry-v2
  (-> handler-registry
      (dissoc :handlers/database-v1 :handlers/database-v2)
      (assoc :handlers/database (:handlers/database-v2 handler-registry))))

(def runtime-options-v1
  {:program runtime-program
   :handler-registry runtime-handler-registry-v1
   :target-specs target-specs
   :fold-registry fold-registry
   :contributions contributions})

(def runtime-options-v2
  (assoc runtime-options-v1
         :handler-registry runtime-handler-registry-v2))

(defn run-example
  "Run all four end-to-end capabilities and return inspectable values."
  []
  (let [old-generation (cordure/compile-program program-v1)
        new-generation (cordure/compile-program program-v2)
        input {:request/id "example"}
        root (cordure/refold target-specs fold-registry contributions)]
    {:old-result (cordure/run old-generation handler-registry :application input)
     :new-result (cordure/run new-generation handler-registry :application input)
     :health-result (cordure/run new-generation handler-registry :health input)
     :snapshot {:generation new-generation
                :contributions contributions
                :root root}}))

(defn run-runtime-example
  "Prepare, atomically switch, and retain two immutable RuntimeBundles.

  The atom belongs to this example application, never to the functional core."
  []
  (let [old-bundle (cordure/prepare-runtime runtime-options-v1)
        new-bundle (cordure/prepare-runtime runtime-options-v2)
        current-runtime (atom old-bundle)
        input {:request/id "runtime-example"}
        before-switch
        (cordure/run-runtime @current-runtime :application input)
        _ (reset! current-runtime new-bundle)
        active-bundle @current-runtime
        after-switch
        (cordure/run-runtime active-bundle :application input)
        pinned-old
        (cordure/run-runtime old-bundle :application input)]
    {:before-switch before-switch
     :after-switch after-switch
     :pinned-old pinned-old
     :root (:root active-bundle)}))
