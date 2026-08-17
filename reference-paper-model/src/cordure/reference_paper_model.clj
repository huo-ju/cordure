(ns cordure.reference-paper-model
  "A deliberately small executable oracle for the paper's provider/consumer ordering.
   Production namespaces never require this reference model.")

(defn empty-context []
  {:components {}
   :bindings {}
   :log []})

(defn add-component
  [context {:keys [component/id requires provides] :as component}]
  (when (get-in context [:components id])
    (throw (ex-info "Component already exists" {:component/id id})))
  (assoc-in context [:components id]
            (assoc component
                   :requires (set requires)
                   :provides (or provides {})
                   :status :inactive
                   :committed {})))

(defn- active-provider [context key]
  (some (fn [[id component]]
          (when (and (= :active (:status component))
                     (contains? (:provides component) key))
            [id (get-in component [:provides key])]))
        (sort-by (comp pr-str key) (:components context))))

(defn- target [context component]
  (let [resolved (into {} (map (fn [key] [key (active-provider context key)]))
                       (:requires component))]
    (when (every? some? (vals resolved)) resolved)))

(defn quiesce
  "Activates satisfiable fibers until a fixed point, committing provider identity and value."
  [context]
  (loop [context context]
    (if-let [[id committed]
             (some (fn [[id component]]
                     (when (and (= :inactive (:status component))
                                (or (empty? (:requires component))
                                    (target context component)))
                       [id (or (target context component) {})]))
                   (sort-by (comp pr-str key) (:components context)))]
      (let [component (get-in context [:components id])]
        (recur (-> context
                   (assoc-in [:components id :status] :active)
                   (assoc-in [:components id :committed] committed)
                   (update :bindings merge
                           (into {} (map (fn [[k v]] [k {:provider id :value v}]))
                                 (:provides component)))
                   (update :log conj [:activated id]))))
      context)))

(defn- depends-on-provider? [component provider-id]
  (some #(= provider-id (first %)) (vals (:committed component))))

(defn- withdraw-dependent [context id]
  (let [dependents (for [[child-id component] (:components context)
                         :when (and (= :active (:status component))
                                    (depends-on-provider? component id))]
                     child-id)
        context (reduce withdraw-dependent context dependents)
        component (get-in context [:components id])]
    (if (= :active (:status component))
      (-> context
          ;; Teardown observes the committed view before it is discarded.
          (update :log conj [:teardown id (:committed component)])
          (update :bindings
                  (fn [bindings]
                    (into {} (remove (fn [[_ binding]]
                                       (= id (:provider binding)))) bindings)))
          (assoc-in [:components id :committed] {})
          (assoc-in [:components id :status] :inactive)
          (update :log conj [:deactivated id]))
      context)))

(defn remove-component
  "Marks the provider out of service, drains consumers first, then removes it."
  [context id]
  (when-not (get-in context [:components id])
    (throw (ex-info "Component does not exist" {:component/id id})))
  (-> context
      (withdraw-dependent id)
      (update :components dissoc id)
      quiesce))

(defn execute-effects
  "Runs paper-style effect steps. Each step returns [next-context inverse].
   Completed inverses are accumulated LIFO and run on staleness or failure."
  [context steps guard]
  (loop [context context steps (seq steps) inverses []]
    (if (and steps (guard context))
      (let [outcome (try
                      {:result ((first steps) context)}
                      (catch Exception error {:error error}))]
        (if-let [error (:error outcome)]
          {:context (reduce (fn [ctx inverse] (inverse ctx))
                            context (rseq (vec inverses)))
           :status :failed :error (.getMessage ^Exception error)}
          (let [[next-context inverse] (:result outcome)]
            (recur next-context (next steps)
                   (cond-> inverses inverse (conj inverse))))))
      {:context (if (guard context)
                  context
                  (reduce (fn [ctx inverse] (inverse ctx)) context (rseq (vec inverses))))
       :status (if (guard context) :completed :diverted)
       :inverse (fn [ctx]
                  (reduce (fn [state inverse] (inverse state))
                          ctx (rseq (vec inverses))))})))

(defn replace-provider [context old-id replacement]
  (-> context
      (remove-component old-id)
      (add-component replacement)
      quiesce))

(defn observable
  "Projects the paper model onto the provider/consumer portion of the common
   v0.3 observable. Teardown history is intentionally not part of equality."
  [context]
  {:components
   (into (sorted-set)
         (keep (fn [[id component]]
                 (when (= :active (:status component)) id)))
         (:components context))
   :bindings
   (into (sorted-map)
         (map (fn [[interface {:keys [provider]}]] [interface provider]))
         (:bindings context))
   :committed
   (into (sorted-map)
         (keep (fn [[id component]]
                 (when (= :active (:status component))
                   [id (into (sorted-map)
                             (map (fn [[interface [provider _]]]
                                    [interface provider]))
                             (:committed component))])))
         (:components context))})
