(ns ca.jhuo.cordure.functional.compiler
  "Compile a minimal data Program into a closed, immutable Generation.")

(def ^:private program-keys #{:components :wiring :entries})
(def ^:private component-keys #{:handler :requires :provides})

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- keyword-order [value]
  [(or (namespace value) "") (name value)])

(defn- invalid! [path reason]
  (fail! "Invalid Program"
         {:error/type :program/invalid
          :path path
          :reason reason}))

(defn- validate-program! [program]
  (when-not (map? program)
    (invalid! [] :expected-map))
  (let [unknown (seq (remove program-keys (keys program)))]
    (when unknown
      (invalid! [] :unknown-keys)))
  (let [{:keys [components entries] :as program}
        (if (contains? program :wiring)
          program
          (assoc program :wiring {}))]
    (when-not (map? components)
      (invalid! [:components] :expected-map))
    (when-not (map? (:wiring program))
      (invalid! [:wiring] :expected-map))
    (when-not (set? entries)
      (invalid! [:entries] :expected-set))
    (when (empty? entries)
      (invalid! [:entries] :must-not-be-empty))
    (when-not (every? keyword? (keys components))
      (invalid! [:components] :component-ids-must-be-keywords))
    (doseq [[component-id component] (sort-by (comp keyword-order key) components)]
      (when-not (map? component)
        (invalid! [:components component-id] :expected-map))
      (let [unknown (seq (remove component-keys (keys component)))]
        (when unknown
          (invalid! [:components component-id] :unknown-keys)))
      (when-not (keyword? (:handler component))
        (invalid! [:components component-id :handler]
                  :handler-must-be-keyword))
      (let [requires (get component :requires {})
            provides (get component :provides #{})]
        (when-not (map? requires)
          (invalid! [:components component-id :requires] :expected-map))
        (when-not (every? keyword? (keys requires))
          (invalid! [:components component-id :requires]
                    :dependencies-must-be-keywords))
        (when-not (every? keyword? (vals requires))
          (invalid! [:components component-id :requires]
                    :interfaces-must-be-keywords))
        (when-not (set? provides)
          (invalid! [:components component-id :provides] :expected-set))
        (when-not (every? keyword? provides)
          (invalid! [:components component-id :provides]
                    :interfaces-must-be-keywords))))
    (when-not (every? keyword? entries)
      (invalid! [:entries] :entries-must-be-keywords))
    (doseq [entry (sort-by pr-str entries)]
      (when-not (contains? components entry)
        (invalid! [:entries entry] :unknown-entry)))
    (when-not (every? (fn [[binding _provider]]
                        (and (vector? binding)
                             (= 2 (count binding))
                             (every? keyword? binding)))
                      (:wiring program))
      (invalid! [:wiring] :invalid-binding-key))
    (doseq [[[consumer dependency :as binding] provider]
            (sort-by (comp (juxt (comp keyword-order first)
                                 (comp keyword-order second)) key)
                     (:wiring program))]
      (when-not (contains? components consumer)
        (invalid! [:wiring binding] :unknown-consumer))
      (when-not (contains? (get-in components [consumer :requires] {}) dependency)
        (invalid! [:wiring binding] :unknown-dependency))
      (when-not (keyword? provider)
        (invalid! [:wiring binding] :provider-must-be-keyword)))
    program))

(defn- normalize-components [components]
  (into {}
        (map (fn [[component-id component]]
               [component-id
                (-> component
                    (update :requires #(or % {}))
                    (update :provides #(or % #{})))])
             components)))

(defn- provider-index [components]
  (reduce-kv
   (fn [index component-id {:keys [provides]}]
     (reduce (fn [index interface]
               (update index interface (fnil conj []) component-id))
             index
             provides))
   {}
   components))

(defn- resolve-binding [components providers wiring consumer dependency interface]
  (if (contains? wiring [consumer dependency])
    (let [provider (get wiring [consumer dependency])]
      (when-not (and (contains? components provider)
                     (contains? (get-in components [provider :provides]) interface))
        (fail! "Explicit Provider does not provide the required interface"
               {:error/type :binding/provider-not-total
                :consumer consumer
                :dependency dependency
                :provider provider
                :interface interface}))
      provider)
    (let [candidates (vec (sort-by keyword-order (get providers interface [])))]
      (case (count candidates)
        0 (fail! "No Provider supplies the required interface"
                 {:error/type :binding/provider-missing
                  :consumer consumer
                  :dependency dependency
                  :interface interface})
        1 (first candidates)
        (fail! "More than one Provider supplies the required interface"
               {:error/type :binding/provider-ambiguous
                :consumer consumer
                :dependency dependency
                :interface interface
                :candidates candidates})))))

(defn- compile-bindings [components wiring]
  (let [providers (provider-index components)]
    (reduce
     (fn [bindings [consumer {:keys [requires]}]]
       (reduce
        (fn [bindings [dependency interface]]
          (assoc bindings
                 [consumer dependency]
                 (resolve-binding components providers wiring
                                  consumer dependency interface)))
        bindings
        (sort-by (comp keyword-order key) requires)))
     {}
     (sort-by (comp keyword-order key) components))))

(defn- dependency-graph [components bindings]
  (into {}
        (map (fn [component-id]
               [component-id
                (->> (get-in components [component-id :requires])
                     keys
                     (map #(get bindings [component-id %]))
                     distinct
                     (sort-by keyword-order)
                     vec)]))
        (sort-by keyword-order (keys components))))

(defn- cycle-from [graph node permanent visiting]
  (if-let [position (first (keep-indexed #(when (= %2 node) %1) visiting))]
    [permanent (conj (subvec visiting position) node)]
    (if (contains? permanent node)
      [permanent nil]
      (loop [dependencies (get graph node)
             permanent permanent]
        (if-let [dependency (first dependencies)]
          (let [[permanent cycle]
                (cycle-from graph dependency permanent (conj visiting node))]
            (if cycle
              [permanent cycle]
              (recur (next dependencies) permanent)))
          [(conj permanent node) nil])))))

(defn- find-cycle [graph]
  (loop [nodes (sort-by keyword-order (keys graph))
         permanent #{}]
    (when-let [node (first nodes)]
      (let [[permanent cycle] (cycle-from graph node permanent [])]
        (if cycle
          cycle
          (recur (next nodes) permanent))))))

(defn- execution-plan [graph entry]
  (letfn [(visit [component seen plan]
            (if (contains? seen component)
              [seen plan]
              (let [[seen plan]
                    (reduce (fn [[seen plan] provider]
                              (visit provider seen plan))
                            [seen plan]
                            (get graph component))]
                [(conj seen component) (conj plan component)])))]
    (second (visit entry #{} []))))

(defn compile-program
  "Validate Program data and return a closed Generation.

  The result contains no functions or host handles and can be printed as EDN."
  [program]
  (let [{:keys [components wiring entries]} (validate-program! program)
        components (normalize-components components)
        bindings (compile-bindings components wiring)
        graph (dependency-graph components bindings)]
    (when-let [cycle (find-cycle graph)]
      (fail! "Program dependency graph contains a cycle"
             {:error/type :binding/dependency-cycle
              :cycle/path cycle}))
    {:components components
     :bindings bindings
     :dependency-graph graph
     :execution-plans
     (into {}
           (map (fn [entry] [entry (execution-plan graph entry)]))
           (sort-by keyword-order entries))
     :entries entries}))
