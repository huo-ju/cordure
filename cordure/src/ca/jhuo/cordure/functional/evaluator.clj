(ns ca.jhuo.cordure.functional.evaluator
  "Evaluate one entry from an immutable Generation and an explicit registry.")

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- not-closed! [missing data]
  (fail! "Generation is not closed"
         (merge {:error/type :generation/not-closed
                 :missing missing}
                data)))

(def ^:private generation-keys
  #{:components :bindings :dependency-graph :execution-plans :entries})

(defn- keyword-order [value]
  [(or (namespace value) "") (name value)])

(defn- graph-acyclic? [graph]
  (loop [remaining (set (keys graph))
         resolved #{}]
    (if (empty? remaining)
      true
      (let [ready (set (filter #(every? resolved (get graph %)) remaining))]
        (if (empty? ready)
          false
          (recur (reduce disj remaining ready) (into resolved ready)))))))

(defn- reachable-components [graph entry]
  (loop [pending [entry]
         reachable #{}]
    (if-let [component-id (peek pending)]
      (if (contains? reachable component-id)
        (recur (pop pending) reachable)
        (recur (into (pop pending) (get graph component-id))
               (conj reachable component-id)))
      reachable)))

(defn- validate-generation! [generation]
  (when-not (and (map? generation)
                 (every? #(contains? generation %) generation-keys)
                 (map? (:components generation))
                 (map? (:bindings generation))
                 (map? (:dependency-graph generation))
                 (map? (:execution-plans generation))
                 (set? (:entries generation)))
    (not-closed! :generation-shape {}))
  (let [{:keys [components bindings dependency-graph execution-plans entries]}
        generation]
    (when-not (and (every? keyword? (keys components))
                   (every? keyword? entries)
                   (seq entries))
      (not-closed! :generation-shape {}))
    (doseq [[component-id component]
            (sort-by (comp keyword-order key) components)]
      (when-not (and (map? component)
                     (= #{:handler :requires :provides} (set (keys component)))
                     (keyword? (:handler component))
                     (map? (:requires component))
                     (every? keyword? (keys (:requires component)))
                     (every? keyword? (vals (:requires component)))
                     (set? (:provides component))
                     (every? keyword? (:provides component)))
        (not-closed! :component {:component component-id})))
    (doseq [entry (sort-by keyword-order entries)]
      (when-not (contains? components entry)
        (not-closed! :component {:entry entry :component entry})))
    (let [expected-binding-keys
          (set (mapcat (fn [[component-id component]]
                         (map #(vector component-id %)
                              (keys (:requires component))))
                       components))]
      (when-not (= expected-binding-keys (set (keys bindings)))
        (not-closed! :binding {:reason :binding-key-set-mismatch})))
    (doseq [[[consumer dependency] provider]
            (sort-by (fn [[[component dependency] _provider]]
                       [(keyword-order component) (keyword-order dependency)])
                     bindings)]
      (let [interface (get-in components [consumer :requires dependency])]
        (when-not (contains? components provider)
          (not-closed! :component
                       {:component provider
                        :consumer consumer
                        :dependency dependency}))
        (when-not (contains? (get-in components [provider :provides]) interface)
          (not-closed! :binding
                       {:component consumer
                        :dependency dependency
                        :provider provider
                        :interface interface
                        :reason :provider-not-total}))))
    (when-not (= (set (keys components)) (set (keys dependency-graph)))
      (not-closed! :dependency-graph {:reason :component-key-set-mismatch}))
    (doseq [[component-id graph-providers]
            (sort-by (comp keyword-order key) dependency-graph)]
      (let [expected-providers
            (->> (get-in components [component-id :requires])
                 keys
                 (map #(get bindings [component-id %]))
                 distinct
                 (sort-by keyword-order)
                 vec)]
        (when-not (and (vector? graph-providers)
                       (= (count graph-providers) (count (distinct graph-providers)))
                       (= expected-providers graph-providers))
          (not-closed! :dependency-graph {:component component-id}))))
    (when-not (graph-acyclic? dependency-graph)
      (not-closed! :dependency-graph {:reason :dependency-cycle}))
    (when-not (= entries (set (keys execution-plans)))
      (not-closed! :plan {:reason :entry-key-set-mismatch}))
    (doseq [[entry plan] (sort-by (comp keyword-order key) execution-plans)]
      (when-not (and (vector? plan)
                     (= (count plan) (count (distinct plan)))
                     (= entry (peek plan))
                     (= (reachable-components dependency-graph entry) (set plan)))
        (not-closed! :plan {:entry entry :reason :invalid-reachability}))
      (loop [remaining plan
             evaluated #{}]
        (when-let [component-id (first remaining)]
          (when-not (contains? components component-id)
            (not-closed! :component {:entry entry :component component-id}))
          (doseq [provider (get dependency-graph component-id)]
            (when-not (contains? evaluated provider)
              (not-closed! :plan
                           {:entry entry
                            :component component-id
                            :provider provider
                            :reason :provider-not-before-consumer})))
          (recur (next remaining) (conj evaluated component-id)))))
    generation))

(defn- validate-generation-entry! [generation entry]
  (validate-generation! generation)
  (when-not (contains? (:entries generation) entry)
    (fail! "Entry is not present in Generation"
           {:error/type :generation/entry-missing
            :entry entry}))
  (get-in generation [:execution-plans entry]))

(defn- resolve-handler [registry component-id handler-key]
  (if-not (and (map? registry) (contains? registry handler-key))
    (fail! "Handler is missing from registry"
           {:error/type :run/handler-missing
            :component component-id
            :handler handler-key})
    (let [handler (get registry handler-key)]
      (when (var? handler)
        (fail! "Handler Var cannot pin a function version"
               {:error/type :run/handler-not-pinned
                :component component-id
                :handler handler-key}))
      (when-not (ifn? handler)
        (fail! "Handler registry value is not callable"
               {:error/type :run/handler-not-callable
                :component component-id
                :handler handler-key}))
      handler)))

(defn preflight-handler-registry
  "Validate every Generation component's handler without executing handlers.

  This implementation helper is used by RuntimeBundle preparation. Direct Vars
  are rejected because their mutable roots cannot pin a function version."
  [generation handler-registry]
  (validate-generation! generation)
  (doseq [[component-id {:keys [handler]}]
          (sort-by (comp keyword-order key) (:components generation))]
    (resolve-handler handler-registry component-id handler))
  handler-registry)

(defn run
  "Evaluate the subgraph for entry once, returning the entry handler's result.

  Handler exceptions are deliberately not caught or wrapped."
  [generation handler-registry entry input]
  (let [plan (validate-generation-entry! generation entry)
        components (:components generation)
        bindings (:bindings generation)
        results
        (reduce
         (fn [results component-id]
           (let [{:keys [handler requires]} (get components component-id)
                 handler-fn (resolve-handler handler-registry component-id handler)
                 dependencies
                 (into {}
                       (map (fn [[dependency _interface]]
                              [dependency
                               (get results (get bindings [component-id dependency]))]))
                       requires)]
             (assoc results component-id
                    (handler-fn {:component/id component-id
                                 :dependencies dependencies
                                 :input input}))))
         {}
         plan)]
    (get results entry)))
