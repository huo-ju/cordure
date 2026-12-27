(ns ca.jhuo.harness.runtime
  "Pure HarnessBundle preparation plus small application publication helpers."
  (:require [ca.jhuo.cordure :as cordure]
            [ca.jhuo.harness.composition :as composition]
            [ca.jhuo.harness.schema :as schema]))

(def agent-entry :harness/agent)

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- registry-reference! [registry registry-kind target item-id key]
  (when-not (keyword? key)
    (fail! "Harness descriptor reference must be a keyword"
           {:error/type :harness/descriptor-invalid
            :target target
            :item/id item-id
            :reference/kind registry-kind}))
  (when-not (contains? registry key)
    (fail! "Harness descriptor reference is missing from its registry"
           {:error/type :harness/reference-missing
            :target target
            :item/id item-id
            :reference/kind registry-kind
            :reference/key key})))

(defn- validate-prompt! [section index]
  (when-not (or (string? section)
                (and (map? section) (string? (:content section))))
    (fail! "Prompt section must be a string or contain string :content"
           {:error/type :harness/descriptor-invalid
            :target :harness/prompt-sections
            :item/id index})))

(defn- validate-root-references! [root handler-registry adapter-registry]
  (doseq [[index section]
          (map-indexed vector (:harness/prompt-sections root))]
    (validate-prompt! section index))
  (doseq [[index hook] (map-indexed vector (:harness/hooks root))]
    (when-not (map? hook)
      (fail! "Hook descriptor must be a map"
             {:error/type :harness/descriptor-invalid
              :target :harness/hooks
              :item/id index}))
    (registry-reference! handler-registry :handler :harness/hooks index
                         (:handler hook)))
  (doseq [[index layer] (map-indexed vector (:harness/middleware root))]
    (when-not (and (map? layer)
                   (#{:model/request :tool/invoke} (:command/type layer))
                   (every? #{:command/type :adapter :prepare} (keys layer)))
      (fail! "Invalid execution middleware descriptor"
             {:error/type :harness/descriptor-invalid
              :target :harness/middleware
              :item/id index}))
    (registry-reference! adapter-registry :adapter :harness/middleware index (:adapter layer))
    (when (contains? layer :prepare)
      (registry-reference! handler-registry :handler :harness/middleware index (:prepare layer))))
  (doseq [[tool-name descriptor] (:harness/tools root)]
    (when-not (map? descriptor)
      (fail! "Tool descriptor must be a map"
             {:error/type :harness/descriptor-invalid
              :target :harness/tools
              :item/id tool-name}))
    (registry-reference! adapter-registry :adapter :harness/tools tool-name
                         (:adapter descriptor))
    (when-let [prepare (:prepare-adapter descriptor)]
      (registry-reference! adapter-registry :adapter :harness/tools tool-name prepare))
    (when (contains? descriptor :recovery)
      (when-not (#{:retry :reconcile :unknown} (:recovery descriptor))
        (fail! "Unknown tool recovery policy" {:error/type :harness/descriptor-invalid :item/id tool-name}))
      (when (#{:reconcile :unknown} (:recovery descriptor))
        (when-not (:managed? descriptor)
          (fail! "Effect adapters must own their cancellation boundary" {:error/type :harness/descriptor-invalid :item/id tool-name}))
        (registry-reference! adapter-registry :adapter :harness/tools tool-name (:recover-adapter descriptor))))
    (doseq [key [:input-schema :output-schema] :when (contains? descriptor key)]
      (schema/assert-schema! (get descriptor key))))
  (doseq [[model-name descriptor] (:harness/models root)]
    (when-not (map? descriptor)
      (fail! "Model descriptor must be a map"
             {:error/type :harness/descriptor-invalid
              :target :harness/models
              :item/id model-name}))
    (registry-reference! adapter-registry :adapter :harness/models model-name
                         (:adapter descriptor))
    (when-let [prepare (:prepare-request descriptor)]
      (registry-reference! handler-registry :handler :harness/models model-name prepare)))
  (doseq [[tool-name descriptor] (:harness/task-contracts root)]
    (when-not (and (= tool-name (:tool-name descriptor))
                   (string? (:id descriptor)) (string? (:suite-id descriptor))
                   (vector? (:capabilities descriptor)) (seq (:capabilities descriptor))
                   (vector? (:required-capabilities descriptor))
                   (vector? (:suffixes descriptor)) (seq (:suffixes descriptor))
                   (every? string? (:suffixes descriptor))
                   (vector? (:keyword-values descriptor))
                   (every? #(and (vector? %) (seq %) (every? string? %)) (:keyword-values descriptor)))
      (fail! "Invalid task contract descriptor" {:error/type :task/descriptor :tool tool-name}))
    (doseq [operation [:schemas :cases :equivalent :witness]]
      (registry-reference! handler-registry :handler :harness/task-contracts tool-name
                           (get-in descriptor [:handlers operation]))))
  root)

(defn prepare-harness
  "Purely build and preflight one complete immutable HarnessBundle."
  [host catalog]
  (let [{:keys [adapter-registry catalog declared-handler-registry] :as assembled}
        (composition/assemble host catalog)
        _ (when-not (contains? (get-in assembled [:program :entries])
                               agent-entry)
            (fail! "Harness Program is missing the fixed Agent entry"
                   {:error/type :harness/entry-missing
                    :entry agent-entry}))
        runtime-options (select-keys assembled
                                     [:program :handler-registry :target-specs
                                      :fold-registry :contributions])
        runtime (cordure/prepare-runtime runtime-options)
        root (:root runtime)]
    (validate-root-references! root (or declared-handler-registry (:handler-registry runtime))
                               adapter-registry)
    (cond-> {:runtime runtime
             :adapter-registry adapter-registry
             :catalog catalog}
      declared-handler-registry (assoc :declared-handler-registry declared-handler-registry))))

(defn runtime-view
  "Return the pure view supplied to a turn from one captured HarnessBundle."
  [bundle]
  {:root (get-in bundle [:runtime :root])
   :handler-registry (or (:declared-handler-registry bundle)
                         (get-in bundle [:runtime :handler-registry]))})

(defn run-entry
  "Run a Cordure entry while explicitly injecting this bundle's Root view."
  [bundle entry input]
  (cordure/run-runtime
   (:runtime bundle)
   entry
   {:runtime-view (runtime-view bundle)
    :input input}))

(defn publish!
  "Build a candidate completely, then atomically publish it to active-bundle.

  If candidate preparation throws, reset! is never reached and the current
  bundle is unchanged. The atom belongs to the application, not the Harness."
  [active-bundle host catalog]
  (let [candidate (prepare-harness host catalog)]
    (reset! active-bundle candidate)))
