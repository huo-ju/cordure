(ns ca.jhuo.harness.scope
  "Lower Harness service scopes to explicit Cordure Program bindings."
  (:require [clojure.set :as set]))

(def ^:private root-scope :harness/host)
(def ^:private root-realm :harness.scope/root)
(def ^:private scope-keys #{:parent :isolate :inject :overrides})
(def ^:private injection-keys #{:provider :defaults :merge-metadata})

(defn- invalid! [path reason]
  (throw (ex-info "Invalid Harness composition input"
                  {:error/type :harness/invalid :path path :reason reason})))

(defn- id? [value]
  (or (keyword? value) (string? value)))

(defn validate! [scope path]
  (when-not (map? scope)
    (invalid! path :expected-map))
  (when-not (every? scope-keys (keys scope))
    (invalid! path :invalid-scope-keys))
  (when-not (id? (get scope :parent root-scope))
    (invalid! (conj path :parent) :expected-keyword-or-string))
  (doseq [section [:isolate :inject :overrides]]
    (let [values (get scope section {})]
      (when-not (map? values)
        (invalid! (conj path section) :expected-map))
      (when-not (every? keyword? (keys values))
        (invalid! (conj path section) :keys-must-be-keywords))
      (doseq [[service value] (sort-by (comp pr-str key) values)]
        (let [path (conj path section service)]
          (case section
            :isolate
            (when-not (or (true? value) (id? value))
              (invalid! path :expected-realm-label))
            :inject
            (do
              (when-not (and (map? value) (every? injection-keys (keys value)))
                (invalid! path :invalid-injection))
              (when-not (keyword? (:provider value))
                (invalid! (conj path :provider) :expected-keyword))
              (when-not (map? (get value :defaults {}))
                (invalid! (conj path :defaults) :expected-map))
              (when (and (contains? value :merge-metadata)
                         (not (keyword? (:merge-metadata value))))
                (invalid! (conj path :merge-metadata) :expected-keyword)))
            :overrides
            (when-not (map? value)
              (invalid! path :expected-map)))))))
  scope)

(defn- path-to-root [scopes scope]
  (loop [path [scope]
         seen #{scope}]
    (let [owner (peek path)
          parent (get-in scopes [owner :parent] root-scope)]
      (cond
        (= owner root-scope) path
        (contains? seen parent)
        (throw (ex-info "Harness service scopes contain a parent cycle"
                        {:error/type :harness/scope-cycle :scope/path (conj path parent)}))
        (and (not= parent root-scope) (not (contains? scopes parent)))
        (throw (ex-info "Harness service scope parent is missing"
                        {:error/type :harness/scope-parent-missing
                         :scope owner :parent parent}))
        :else (recur (conj path parent) (conj seen parent))))))

(defn- service-scope [scopes path service]
  (if-let [boundary (some #(when (contains? (get-in scopes [% :isolate]) service) %) path)]
    (let [label (get-in scopes [boundary :isolate service])]
      {:visible (conj (into [] (take-while #(not= boundary %)) path) boundary)
       :realm (if (true? label) [boundary service] label)
       :boundary boundary})
    {:visible path :realm root-realm}))

(defn- provider-index [components component-scopes]
  (reduce-kv
   (fn [index component-id component]
     (let [provides (:provides component)]
       (if (set? provides)
         (reduce (fn [index service]
                   (update-in index [service (get component-scopes component-id)]
                              (fnil conj []) component-id))
                 index provides)
         index)))
   {} components))

(defn- validate-injections! [scopes paths providers component-scopes registry]
  (doseq [[scope {:keys [inject]}] (sort-by (comp pr-str key) scopes)
          [service {:keys [provider merge-metadata]}] (sort-by (comp pr-str key) inject)]
    (let [provider-scope (get component-scopes provider)
          path (get paths scope)
          realm (:realm (service-scope scopes path service))
          provider-realm (:realm (service-scope scopes (get paths provider-scope) service))
          named-realm? (and (id? realm) (not= root-realm realm))
          context {:scope scope :interface service :provider provider}]
      (when-not (some #{provider} (get-in providers [service provider-scope]))
        (throw (ex-info "Explicit Provider does not provide the required interface"
                        (assoc context :error/type :binding/provider-not-total))))
      (when-not (and (= realm provider-realm)
                     (or named-realm? (some #{provider-scope} path)))
        (throw (ex-info "Scope injection refers to a Provider outside its service realm"
                        (assoc context :error/type :binding/provider-out-of-scope))))
      (when (and merge-metadata (not (contains? registry merge-metadata)))
        (throw (ex-info "Scope injection metadata merge handler is missing"
                        (assoc context :error/type :harness/reference-missing
                               :reference/kind :handler :reference/key merge-metadata)))))))

(defn- nearest-binding [scopes providers visible service]
  (some (fn [owner]
          (if-let [injection (get-in scopes [owner :inject service])]
            {:injection injection
             :owner owner
             :candidates [(:provider injection)]}
            (when-let [candidates (seq (get-in providers [service owner]))]
              {:candidates candidates})))
        visible))

(defn- resolve-binding [{:keys [scopes paths providers component-scopes]}
                        wiring consumer dependency service]
  (let [scope (get component-scopes consumer)
        {:keys [visible boundary]} (service-scope scopes (get paths scope) service)
        {:keys [injection candidates]} (nearest-binding scopes providers visible service)
        binding [consumer dependency]
        context (cond-> {:consumer consumer :dependency dependency
                         :interface service :scope scope}
                  boundary (assoc :isolation/scope boundary))
        provider
        (if (contains? wiring binding)
          (let [explicit (get wiring binding)
                provider-scope (get component-scopes explicit)]
            (when (and provider-scope
                       (not (some #{provider-scope} visible))
                       (not= explicit (:provider injection)))
              (throw (ex-info "Explicit wiring refers to a Provider outside its scope"
                              (assoc context :error/type :binding/provider-out-of-scope
                                     :provider explicit))))
            explicit)
          (case (count candidates)
            0 (throw (ex-info "No Provider supplies the required interface in scope"
                              (assoc context :error/type :binding/provider-missing)))
            1 (first candidates)
            (throw (ex-info "More than one Provider supplies the required interface in scope"
                            (assoc context :error/type :binding/provider-ambiguous
                                   :candidates (vec (sort-by pr-str candidates)))))))
        injection (when (= provider (:provider injection)) injection)
        layers (into (if (contains? injection :defaults) [(:defaults injection)] [])
                     (keep #(get-in scopes [% :overrides service]))
                     (rseq visible))]
    (cond-> {:provider provider}
      (or (seq layers) (:merge-metadata injection))
      (assoc :metadata {:layers layers :handler (:merge-metadata injection)}))))

(defn- project-injections [{:keys [scopes paths providers component-scopes]}
                            component-id requires]
  (let [scope (get component-scopes component-id)
        path (get paths scope)
        services (into #{} (mapcat #(keys (get-in scopes [% :inject]))) path)
        injections
        (keep (fn [service]
                (let [{:keys [visible]} (service-scope scopes path service)
                      {:keys [injection owner]} (nearest-binding scopes providers visible service)]
                  (when injection
                    [service (:provider injection) owner])))
              (sort-by pr-str services))
        supplies-view? (some #(= component-id (second %)) injections)]
    (reduce
     (fn [result [service provider owner]]
       (cond
         (= component-id provider) result
         ;; Co-owned providers must declare dependencies on each other explicitly.
         (and supplies-view? (= scope owner)) result
         (some #{service} (vals requires)) result
         (contains? requires service)
         (throw (ex-info "Injected service conflicts with a dependency alias"
                         {:error/type :binding/dependency-conflict
                          :consumer component-id :dependency service :interface service}))
         :else (assoc result service service)))
     requires injections)))

(defn- lower-component [state context component-id component]
  (let [requires (get component :requires {})]
    (if (and (keyword? component-id) (map? component) (map? requires)
             (every? keyword? (keys requires)) (every? keyword? (vals requires)))
      (let [projected (project-injections context component-id requires)]
        (reduce
         (fn [state [dependency service]]
           (let [{:keys [provider metadata]}
                 (resolve-binding context (:wiring state) component-id dependency service)]
             (cond-> (assoc-in state [:wiring [component-id dependency]] provider)
               metadata (assoc-in [:metadata component-id dependency] metadata))))
         (cond-> state
           (not= projected requires) (assoc-in [:components component-id :requires] projected))
         (sort-by (comp pr-str key) projected)))
      state)))

(defn- metadata-handler [handler metadata registry]
  (let [dependencies
        (into {}
              (map (fn [[dependency {:keys [layers handler]}]]
                     [dependency {:layers layers :merge-fn (get registry handler)}]))
              metadata)]
    (fn [context]
      (handler
       (assoc context :service-metadata
              (into {}
                    (map (fn [[dependency {:keys [layers merge-fn]}]]
                           [dependency (if merge-fn
                                         (merge-fn layers)
                                         (apply merge layers))]))
                    dependencies))))))

(defn- pin-metadata [program registry metadata]
  (let [components (:components program)
        used-handlers (set/union (set (keys registry))
                                 (into #{} (keep :handler) (vals components)))
        free-ids (remove used-handlers
                         (map #(keyword "harness.scope" (str "metadata-" %)) (range)))
        wrapped (filter (fn [[id _]] (contains? registry (get-in components [id :handler])))
                        (sort-by (comp pr-str key) metadata))]
    (reduce
     (fn [result [handler-id [id metadata]]]
       (let [handler (get-in components [id :handler])]
         (-> result
             (assoc-in [:program :components id :handler] handler-id)
             (assoc-in [:handler-registry handler-id]
                       (metadata-handler (get registry handler) metadata registry)))))
     (cond-> {:program program :handler-registry registry}
       (seq wrapped) (assoc :declared-handler-registry registry))
     (map vector free-ids wrapped))))

(defn lower [program handler-registry component-owners scopes]
  (if (empty? scopes)
    {:program program :handler-registry handler-registry}
    (let [components (:components program)
          component-scopes (into {}
                                 (map (fn [[id owner]]
                                        [id (if (contains? scopes owner) owner root-scope)]))
                                 component-owners)
          paths (into {root-scope [root-scope]}
                      (map (fn [owner] [owner (path-to-root scopes owner)]))
                      (sort-by pr-str (keys scopes)))
          providers (provider-index components component-scopes)
          context {:scopes scopes :paths paths
                   :providers providers :component-scopes component-scopes}
          _ (validate-injections! scopes paths providers component-scopes handler-registry)
          {:keys [components wiring metadata]}
          (reduce (fn [state [id component]] (lower-component state context id component))
                  {:components components :wiring (:wiring program) :metadata {}}
                  (sort-by (comp pr-str key) components))]
      (pin-metadata (assoc program :components components :wiring wiring)
                    handler-registry metadata))))
