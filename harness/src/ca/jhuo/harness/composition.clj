(ns ca.jhuo.harness.composition
  "Pure plugin catalog operations and Harness assembly.

  A catalog is an ordinary value. Assembly turns its owner-local fragments into
  the ordinary Program, registries, and Contributions consumed by Cordure."
  (:require [ca.jhuo.harness.scope :as scope]))

(def target-specs
  {:harness/prompt-sections {:fold :harness.fold/ordered}
   :harness/tools {:fold :harness.fold/unique-map}
   :harness/task-contracts {:fold :harness.fold/unique-map}
   :harness/hooks {:fold :harness.fold/ordered}
   :harness/middleware {:fold :harness.fold/ordered}
   :harness/models {:fold :harness.fold/unique-map}})

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- invalid! [path reason]
  (fail! "Invalid Harness composition input"
         {:error/type :harness/invalid
          :path path
          :reason reason}))

(defn- valid-id? [value]
  (or (keyword? value) (string? value)))

(defn- id-order [value]
  (cond
    (keyword? value) [0 (or (namespace value) "") (name value)]
    (string? value) [1 "" value]
    :else [2 "" (pr-str value)]))

(defn ordered
  "Harness ordered fold.

  Assembly places plugin and local ranks in each ordered value. The ranks are
  data, so this does not change Cordure's identity-ordered built-in fold."
  [{:keys [contributions]}]
  (->> contributions
       (sort-by (fn [{:keys [owner contribution/id value]}]
                  [(:plugin/rank value)
                   (:local/rank value)
                   (id-order owner)
                   (id-order id)]))
       (mapv (comp :value :value))))

(defn unique-map
  "Harness-local fold for map-entry values `{:key k :value v}`."
  [{:keys [target contributions]}]
  (reduce
   (fn [result contribution]
     (let [entry (:value contribution)]
       (when-not (and (map? entry)
                      (= #{:key :value} (set (keys entry))))
         (fail! "unique-map contribution must contain :key and :value"
                {:error/type :fold/invalid-entry
                 :target target
                 :owner (:owner contribution)
                 :contribution/id (:contribution/id contribution)}))
       (let [key (:key entry)]
         (when (contains? result key)
           (fail! "unique-map contains a duplicate key"
                  {:error/type :fold/conflict
                   :target target
                   :key key
                   :owner (:owner contribution)
                   :contribution/id (:contribution/id contribution)}))
         (assoc result key (:value entry)))))
   {}
   contributions))

(def fold-registry
  {:harness.fold/ordered ordered
   :harness.fold/unique-map unique-map})

(def empty-catalog {:plugins {} :order []})

(def ^:private fragment-keys
  #{:plugin/id :program :handlers :contributions :adapters})
(def ^:private host-keys
  #{:program :handlers :contributions :adapters})
(def ^:private program-keys #{:components :wiring :entries})
(def ^:private contribution-keys #{:target :value :order})
(def ^:private ordered-targets
  #{:harness/prompt-sections :harness/hooks :harness/middleware})

(defn- validate-program-fragment! [program path]
  (when-not (map? program)
    (invalid! path :expected-map))
  (when-not (= program-keys (set (keys program)))
    (invalid! path :invalid-program-fragment-keys))
  (when-not (map? (:components program))
    (invalid! (conj path :components) :expected-map))
  (when-not (map? (:wiring program))
    (invalid! (conj path :wiring) :expected-map))
  (when-not (set? (:entries program))
    (invalid! (conj path :entries) :expected-set))
  program)

(defn- validate-registry! [registry path]
  (when-not (map? registry)
    (invalid! path :expected-map))
  (when-not (every? keyword? (keys registry))
    (invalid! path :keys-must-be-keywords))
  (doseq [[registry-key value] (sort-by (comp id-order key) registry)]
    (when (var? value)
      (invalid! (conj path registry-key) :var-not-pinned))
    (when-not (ifn? value)
      (invalid! (conj path registry-key) :not-callable)))
  registry)

(defn- validate-contributions! [contributions path]
  (when-not (map? contributions)
    (invalid! path :expected-map))
  (when-not (every? valid-id? (keys contributions))
    (invalid! path :ids-must-be-keywords-or-strings))
  (doseq [[contribution-id contribution]
          (sort-by (comp id-order key) contributions)]
    (when-not (map? contribution)
      (invalid! (conj path contribution-id) :expected-map))
    (when-not (and (contains? contribution :target)
                   (contains? contribution :value)
                   (every? contribution-keys (keys contribution)))
      (invalid! (conj path contribution-id) :invalid-contribution))
    (when-not (contains? target-specs (:target contribution))
      (fail! "Harness contribution refers to an unknown target"
             {:error/type :harness/target-missing
              :target (:target contribution)
              :contribution/id contribution-id}))
    (when (and (contains? contribution :order)
               (not (contains? ordered-targets (:target contribution))))
      (invalid! (conj path contribution-id :order) :order-not-supported))
    (when-not (integer? (get contribution :order 0))
      (invalid! (conj path contribution-id :order) :expected-integer)))
  contributions)

(defn- validate-owner-fragment! [fragment path expected-keys optional-keys]
  (when-not (map? fragment)
    (invalid! path :expected-map))
  (when-not (and (every? #(contains? fragment %) expected-keys)
                 (every? #(or (contains? expected-keys %)
                              (contains? optional-keys %))
                         (keys fragment)))
    (invalid! path :invalid-fragment-keys))
  (validate-program-fragment! (:program fragment) (conj path :program))
  (validate-registry! (:handlers fragment) (conj path :handlers))
  (validate-contributions! (:contributions fragment)
                           (conj path :contributions))
  (validate-registry! (:adapters fragment) (conj path :adapters))
  fragment)

(defn- validate-fragment-at! [fragment path]
  (validate-owner-fragment! fragment path fragment-keys #{:scope})
  (when-not (valid-id? (:plugin/id fragment))
    (invalid! (conj path :plugin/id) :expected-keyword-or-string))
  (when (= :harness/host (:plugin/id fragment))
    (invalid! (conj path :plugin/id) :reserved-id))
  (when (contains? fragment :scope)
    (scope/validate! (:scope fragment) (conj path :scope)))
  fragment)

(defn- validate-fragment! [fragment]
  (validate-fragment-at! fragment [:plugin]))

(defn- validate-catalog! [catalog]
  (when-not (and (map? catalog)
                 (= #{:plugins :order} (set (keys catalog))))
    (invalid! [:catalog] :invalid-catalog))
  (let [{:keys [plugins order]} catalog]
    (when-not (map? plugins)
      (invalid! [:catalog :plugins] :expected-map))
    (when-not (vector? order)
      (invalid! [:catalog :order] :expected-vector))
    (when-not (every? valid-id? (keys plugins))
      (invalid! [:catalog :plugins] :ids-must-be-keywords-or-strings))
    (when-not (every? valid-id? order)
      (invalid! [:catalog :order] :ids-must-be-keywords-or-strings))
    (when-not (= (count order) (count (distinct order)))
      (invalid! [:catalog :order] :duplicate-plugin-id))
    (when-not (= (set order) (set (keys plugins)))
      (invalid! [:catalog :order] :must-list-every-plugin-once))
    (doseq [plugin-id (sort-by id-order (keys plugins))]
      (let [fragment (get plugins plugin-id)]
        (validate-fragment-at! fragment [:catalog :plugins plugin-id])
        (when-not (= plugin-id (:plugin/id fragment))
          (invalid! [:catalog :plugins plugin-id :plugin/id]
                    :does-not-match-catalog-key)))))
  catalog)

(defn install-plugin
  "Return a catalog with a new fragment appended to the explicit order."
  [catalog fragment]
  (let [catalog (validate-catalog! catalog)
        fragment (validate-fragment! fragment)
        plugin-id (:plugin/id fragment)]
    (when (contains? (:plugins catalog) plugin-id)
      (fail! "Plugin is already installed"
             {:error/type :harness/plugin-already-installed
              :plugin/id plugin-id}))
    {:plugins (assoc (:plugins catalog) plugin-id fragment)
     :order (conj (:order catalog) plugin-id)}))

(defn remove-plugin
  "Return a catalog without plugin-id. Missing ids use dissoc/no-op semantics."
  [catalog plugin-id]
  (let [catalog (validate-catalog! catalog)]
    {:plugins (dissoc (:plugins catalog) plugin-id)
     :order (into [] (remove #(= plugin-id %)) (:order catalog))}))

(defn replace-plugin
  "Replace the whole fragment for an installed id without changing its rank."
  [catalog fragment]
  (let [catalog (validate-catalog! catalog)
        fragment (validate-fragment! fragment)
        plugin-id (:plugin/id fragment)]
    (when-not (contains? (:plugins catalog) plugin-id)
      (fail! "Plugin is not installed"
             {:error/type :harness/plugin-not-installed
              :plugin/id plugin-id}))
    (assoc-in catalog [:plugins plugin-id] fragment)))

(defn reorder-plugins
  "Return a catalog with a complete, duplicate-free explicit plugin order."
  [catalog order]
  (validate-catalog! (assoc (validate-catalog! catalog) :order order)))

(defn- conflict! [kind key existing-owner incoming-owner]
  (fail! "Harness owners define the same key"
         {:error/type :harness/conflict
          :kind kind
          :key key
          :owners [existing-owner incoming-owner]}))

(defn- merge-owned [state owner kind values]
  (reduce
   (fn [{:keys [result owners]} [key value]]
     (if-let [existing-owner (get owners key)]
       (conflict! kind key existing-owner owner)
       {:result (assoc result key value)
        :owners (assoc owners key owner)}))
   state
   (sort-by (comp pr-str key) values)))

(defn- assembled-contribution [plugin-rank contribution]
  (let [{:keys [target value]} contribution]
    {:target target
     :value (if (contains? ordered-targets target)
              {:plugin/rank plugin-rank
               :local/rank (get contribution :order 0)
               :value value}
              value)}))

(defn assemble
  "Assemble host and ordered plugin fragments into Cordure runtime options.

  This function validates only Harness composition contracts. `prepare-harness`
  subsequently delegates Program closure and Refold semantics to Cordure."
  [host catalog]
  (validate-owner-fragment! host [:host] host-keys #{})
  (let [catalog (validate-catalog! catalog)
        owners (into [[:harness/host -1 host]]
                     (map-indexed
                      (fn [rank plugin-id]
                        [plugin-id rank (get-in catalog [:plugins plugin-id])])
                      (:order catalog)))
        initial {:components {:result {} :owners {}}
                 :wiring {:result {} :owners {}}
                 :handlers {:result {} :owners {}}
                 :adapters {:result {} :owners {}}
                 :entries #{}
                 :contributions {}}
        assembled
        (reduce
         (fn [state [owner rank fragment]]
           (-> state
               (update :components merge-owned owner :program/component
                       (get-in fragment [:program :components]))
               (update :wiring merge-owned owner :program/wiring
                       (get-in fragment [:program :wiring]))
               (update :handlers merge-owned owner :handler
                       (:handlers fragment))
               (update :adapters merge-owned owner :adapter
                       (:adapters fragment))
               (update :entries into (get-in fragment [:program :entries]))
               (assoc-in [:contributions owner]
                         (into {}
                               (map (fn [[contribution-id contribution]]
                                      [contribution-id
                                       (assembled-contribution rank contribution)]))
                               (:contributions fragment)))))
         initial
         owners)
        scopes (into {}
                     (keep (fn [[owner _ fragment]]
                             (when-let [scope (:scope fragment)]
                               [owner scope])))
                     owners)
        lowered (scope/lower {:components (get-in assembled [:components :result])
                              :wiring (get-in assembled [:wiring :result])
                              :entries (:entries assembled)}
                             (get-in assembled [:handlers :result])
                             (get-in assembled [:components :owners])
                             scopes)]
    (assoc lowered
           :target-specs target-specs
           :fold-registry fold-registry
           :contributions (:contributions assembled)
           :adapter-registry (get-in assembled [:adapters :result])
           :catalog catalog)))
