(ns ca.jhuo.cordure.fold
  "Owner-attributed contributions and deterministic refolding."
  (:require [ca.jhuo.cordure.merkle :as merkle]
            [ca.jhuo.cordure.root :as root]
            [ca.jhuo.cordure.telemetry :as telemetry]
            [clojure.set :as set]))

(def required-contribution-keys
  #{:contribution/id :contribution/owner :target :value})

(defn validate-contribution! [contribution]
  (let [missing (remove #(contains? contribution %) required-contribution-keys)]
    (when (seq missing)
      (throw (ex-info "Contribution is missing required fields"
                      {:error/type :contribution/invalid
                       :missing (vec missing)
                       :contribution contribution}))))
  contribution)

(defn contribution-index [contributions]
  (reduce (fn [idx contribution]
            (validate-contribution! contribution)
            (when (contains? (:by-id idx) (:contribution/id contribution))
              (throw (ex-info "Contribution id already exists"
                              {:error/type :contribution/duplicate
                               :id (:contribution/id contribution)})))
            (-> idx
                (update-in [:by-owner (:contribution/owner contribution)]
                           (fnil conj #{}) (:contribution/id contribution))
                (update-in [:by-target (:target contribution)]
                           (fnil conj #{}) (:contribution/id contribution))
                (assoc-in [:by-id (:contribution/id contribution)] contribution)))
          {:by-id {} :by-owner {} :by-target {}}
          contributions))

(defn- topo-order [contributions]
  (let [ids (set (map :contribution/id contributions))
        referenced (set (mapcat #(concat (:before %) (:after %)) contributions))
        missing (set/difference referenced ids)
        _ (when (seq missing)
            (throw (ex-info "Contribution order references a missing dependency"
                            {:error/type :fold/order-dependency-missing
                             :missing missing})))
        edges (reduce
               (fn [m {:keys [contribution/id before after]}]
                 (let [before (set (filter ids before))
                       after (set (filter ids after))]
                   (reduce #(update %1 %2 (fnil conj #{}) id)
                           (reduce #(update %1 id (fnil conj #{}) %2) m before)
                           after)))
               (zipmap ids (repeat #{}))
               contributions)
        incoming (reduce-kv
                  (fn [m from tos]
                    (reduce #(update %1 %2 (fnil conj #{}) from) m tos))
                  (zipmap ids (repeat #{})) edges)]
    (loop [remaining ids
           incoming incoming
           ordered []]
      (if (empty? remaining)
        ordered
        (let [ready (sort-by pr-str (filter #(empty? (get incoming %)) remaining))]
          (when (empty? ready)
            (throw (ex-info "Contribution order contains a cycle"
                            {:error/type :fold/order-cycle
                             :remaining remaining})))
          (let [chosen (first ready)]
            (recur (disj remaining chosen)
                   (reduce #(update %1 %2 disj chosen) incoming (get edges chosen))
                   (conj ordered chosen))))))))

(defn- identity-value [identity contribution]
  (cond
    (keyword? identity) (get (:value contribution) identity)
    (fn? identity) (identity (:value contribution))
    :else (:contribution/id contribution)))

(defn unique-map-fold [{:keys [identity conflict] :or {conflict :reject}}
                       contributions]
  (reduce
   (fn [result contribution]
     (let [k (identity-value identity contribution)]
       (when (nil? k)
         (throw (ex-info "Contribution identity resolved to nil"
                         {:error/type :fold/missing-identity
                          :contribution/id (:contribution/id contribution)})))
       (if (contains? result k)
         (case conflict
           :last-wins (assoc result k (:value contribution))
           :first-wins result
           (throw (ex-info "Duplicate contribution identity"
                           {:error/type :fold/conflict :identity k})))
         (assoc result k (:value contribution)))))
   {}
   (sort-by (comp pr-str :contribution/id) contributions)))

(defn ordered-vector-fold [_ contributions]
  (let [by-id (into {} (map (juxt :contribution/id identity)) contributions)]
    (mapv (comp :value by-id) (topo-order contributions))))

(defn route-trie-fold [{:keys [path] :or {path :route/path}} contributions]
  (reduce
   (fn [trie contribution]
     (let [route-path (get (:value contribution) path)]
       (when-not (and (vector? route-path) (seq route-path))
         (throw (ex-info "Route contribution lacks a non-empty path"
                         {:error/type :fold/route-path
                          :contribution/id (:contribution/id contribution)})))
       (when (contains? (get-in trie route-path {}) :route/value)
         (throw (ex-info "Duplicate route path"
                         {:error/type :fold/conflict :path route-path})))
       (assoc-in trie (conj route-path :route/value) (:value contribution))))
   {} (sort-by (comp pr-str :contribution/id) contributions)))

(defn fold-target [contract contributions]
  (let [fold-fn (case (:fold contract)
                  :unique-map unique-map-fold
                  :ordered-vector ordered-vector-fold
                  :route-trie route-trie-fold
                  (if (fn? (:fold contract))
                    (:fold contract)
                    (throw (ex-info "Unknown fold implementation"
                                    {:error/type :fold/unknown
                                     :fold (:fold contract)}))))]
    (doseq [contribution contributions]
      (when-let [valid? (:input-predicate contract)]
        (when-not (valid? (:value contribution))
          (throw (ex-info "Contribution does not satisfy the input contract"
                          {:error/type :fold/input-schema
                           :contribution/id (:contribution/id contribution)})))))
    (let [output (fold-fn contract contributions)]
      (when-let [valid? (:output-predicate contract)]
        (when-not (valid? output)
          (throw (ex-info "Fold output does not satisfy its contract"
                          {:error/type :fold/output-schema}))))
      output)))

(defn target-root [target-id contract contributions]
  (root/make-root [:fold-target target-id]
                  (or (:schema contract) :fold/v1)
                  (fold-target contract contributions)))

(defn- contribution-id-compare [a b]
  (compare (pr-str a) (pr-str b)))

(defn- sorted-members []
  (sorted-map-by contribution-id-compare))

(defn- select-unique-value [contract members]
  (when (seq members)
    (:value (val (if (= :last-wins (:conflict contract :reject))
                   (last members)
                   (first members))))))

(defn- unique-cache-add [cache contract contribution]
  (let [identity (identity-value (:identity contract) contribution)
        _ (when (nil? identity)
            (throw (ex-info "Contribution identity resolved to nil"
                            {:error/type :fold/missing-identity
                             :contribution/id (:contribution/id contribution)})))
        members (get-in cache [:identity-members identity] (sorted-members))]
    (when (and (seq members) (= :reject (:conflict contract :reject)))
      (throw (ex-info "Duplicate contribution identity"
                      {:error/type :fold/conflict :identity identity})))
    (let [members (assoc members (:contribution/id contribution) contribution)]
      (-> cache
          (assoc-in [:entries (:contribution/id contribution)] contribution)
          (assoc-in [:id->identity (:contribution/id contribution)] identity)
          (assoc-in [:identity-members identity] members)
          (assoc-in [:output identity] (select-unique-value contract members))))))

(defn- unique-cache-remove [cache contract contribution]
  (let [id (:contribution/id contribution)
        identity (get-in cache [:id->identity id]
                         (identity-value (:identity contract) contribution))
        members (dissoc (get-in cache [:identity-members identity]
                                (sorted-members)) id)
        cache (-> cache
                  (update :entries dissoc id)
                  (update :id->identity dissoc id))]
    (if (seq members)
      (-> cache
          (assoc-in [:identity-members identity] members)
          (assoc-in [:output identity] (select-unique-value contract members)))
      (-> cache
          (update :identity-members dissoc identity)
          (update :output dissoc identity)))))

(defn- dissoc-route-path [trie route-path]
  (letfn [(drop-path [node path]
            (if-let [segment (first path)]
              (let [child (get node segment)
                    next-child (when child (drop-path child (next path)))
                    next-node (if (seq next-child)
                                (assoc node segment next-child)
                                (dissoc node segment))]
                (when (seq next-node) next-node))
              (let [next-node (dissoc node :route/value)]
                (when (seq next-node) next-node))))]
    (or (drop-path trie route-path) {})))

(defn- route-path [contract contribution]
  (let [path-key (:path contract :route/path)
        value (get (:value contribution) path-key)]
    (when-not (and (vector? value) (seq value))
      (throw (ex-info "Route contribution lacks a non-empty path"
                      {:error/type :fold/route-path
                       :contribution/id (:contribution/id contribution)})))
    value))

(defn- route-cache-add [cache contract contribution]
  (let [id (:contribution/id contribution)
        path (route-path contract contribution)]
    (when-let [existing (get-in cache [:path->id path])]
      (throw (ex-info "Duplicate route path"
                      {:error/type :fold/conflict :path path
                       :contribution/id id :existing existing})))
    (-> cache
        (assoc-in [:entries id] contribution)
        (assoc-in [:id->path id] path)
        (assoc-in [:path->id path] id)
        (assoc-in (into [:output] (conj path :route/value))
                  (:value contribution)))))

(defn- route-cache-remove [cache _contract contribution]
  (let [id (:contribution/id contribution)
        path (get-in cache [:id->path id])]
    (-> cache
        (update :entries dissoc id)
        (update :id->path dissoc id)
        (update :path->id dissoc path)
        (update :output dissoc-route-path path))))

(defn- ordered-cache [entries]
  (let [contributions (vals entries)
        by-id entries
        order (topo-order contributions)]
    {:fold :ordered-vector
     :entries entries
     :order order
     :positions (zipmap order (range))
     :output (mapv (comp :value by-id) order)}))

(defn- custom-cache [contract contributions]
  (let [delta (:delta contract)
        state (if-let [init (:init delta)]
                (init contract contributions)
                nil)]
    {:fold :custom
     :entries (into {} (map (juxt :contribution/id identity)) contributions)
     :delta/state state
     :output (if-let [value (:value delta)]
               (value contract state)
               (fold-target contract contributions))}))

(defn- build-fold-cache [contract contributions]
  (case (:fold contract)
    :unique-map
    (reduce #(unique-cache-add %1 contract %2)
            {:fold :unique-map :entries {} :identity-members {}
             :id->identity {} :output {}}
            (sort-by (comp pr-str :contribution/id) contributions))

    :route-trie
    (reduce #(route-cache-add %1 contract %2)
            {:fold :route-trie :entries {} :id->path {} :path->id {}
             :output {}}
            (sort-by (comp pr-str :contribution/id) contributions))

    :ordered-vector
    (ordered-cache (into {} (map (juxt :contribution/id identity)) contributions))

    (custom-cache contract contributions)))

(defn- validate-output! [contract output]
  (when-let [valid? (:output-predicate contract)]
    (when-not (valid? output)
      (throw (ex-info "Fold output does not satisfy its contract"
                      {:error/type :fold/output-schema}))))
  output)

(defn- remove-from-cache [cache contract contribution]
  (case (:fold cache)
    :unique-map (unique-cache-remove cache contract contribution)
    :route-trie (route-cache-remove cache contract contribution)
    :ordered-vector (ordered-cache (dissoc (:entries cache)
                                           (:contribution/id contribution)))
    :custom
    (if-let [remove-fn (get-in contract [:delta :remove])]
      (let [state (remove-fn contract (:delta/state cache) contribution)]
        (-> cache
            (update :entries dissoc (:contribution/id contribution))
            (assoc :delta/state state
                   :output ((get-in contract [:delta :value]) contract state))))
      (build-fold-cache contract
                        (vals (dissoc (:entries cache)
                                      (:contribution/id contribution)))))))

(defn- add-to-cache [cache contract contribution]
  (when-let [valid? (:input-predicate contract)]
    (when-not (valid? (:value contribution))
      (throw (ex-info "Contribution does not satisfy the input contract"
                      {:error/type :fold/input-schema
                       :contribution/id (:contribution/id contribution)}))))
  (case (:fold cache)
    :unique-map (unique-cache-add cache contract contribution)
    :route-trie (route-cache-add cache contract contribution)
    :ordered-vector (ordered-cache (assoc (:entries cache)
                                          (:contribution/id contribution)
                                          contribution))
    :custom
    (if-let [add-fn (get-in contract [:delta :add])]
      (let [state (add-fn contract (:delta/state cache) contribution)]
        (-> cache
            (assoc-in [:entries (:contribution/id contribution)] contribution)
            (assoc :delta/state state
                   :output ((get-in contract [:delta :value]) contract state))))
      (build-fold-cache contract
                        (conj (vec (vals (:entries cache))) contribution)))))

(defn- cache-root [target-id contract cache]
  (root/make-root [:fold-target target-id]
                  (or (:schema contract) :fold/v1)
                  (validate-output! contract (:output cache))))

(defn- full-refold* [contracts contributions]
  (let [unknown-targets (set/difference (set (map :target contributions))
                                        (set (keys contracts)))
        _ (when (seq unknown-targets)
            (throw (ex-info "Contribution targets have no Fold Contract"
                            {:error/type :fold/target-missing
                             :targets unknown-targets})))
        index (contribution-index contributions)
        fold-caches
          (into {}
                (map (fn [[target-id contract]]
                       [target-id
                        (build-fold-cache
                         contract
                         (keep (:by-id index)
                               (get-in index [:by-target target-id] #{})))]))
                contracts)]
    {:contributions index
     :merkle-roots
     (into {}
           (map (fn [target-id]
                  [target-id
                   (merkle/from-entries
                    (keep (:by-id index)
                          (get-in index [:by-target target-id] #{})))]))
           (keys contracts))
     :fold-caches fold-caches
     :target-roots
     (into {}
           (map (fn [[target-id contract]]
                  [target-id
                   (cache-root target-id contract (get fold-caches target-id))]))
           contracts)}))

(defn full-refold [contracts contributions]
  (telemetry/measure :full-fold #(full-refold* contracts contributions)))

(defn- remove-owner* [fold-state contracts owner]
  (let [ids (get-in fold-state [:contributions :by-owner owner] #{})
        affected (set (keep #(get-in fold-state [:contributions :by-id % :target]) ids))
        removed (keep #(get-in fold-state [:contributions :by-id %]) ids)
        remaining (remove #(contains? ids (:contribution/id %))
                          (vals (get-in fold-state [:contributions :by-id])))
        index (contribution-index remaining)
        merkle-roots (reduce (fn [roots contribution]
                               (update roots (:target contribution)
                                       merkle/dissoc-leaf (:contribution/id contribution)))
                             (:merkle-roots fold-state) removed)]
    (assoc (reduce
            (fn [state target-id]
              (let [contract (get contracts target-id)
                    removed-for-target (filter #(= target-id (:target %)) removed)
                    cache (or (get-in state [:fold-caches target-id])
                              (build-fold-cache contract
                                                (keep (:by-id (:contributions state))
                                                      (get-in state [:contributions :by-target
                                                                     target-id] #{}))))
                    next-cache (reduce #(remove-from-cache %1 contract %2)
                                       cache removed-for-target)]
                (-> state
                    (assoc-in [:fold-caches target-id] next-cache)
                    (assoc-in [:target-roots target-id]
                              (cache-root target-id contract next-cache)))))
            (assoc fold-state :contributions index :merkle-roots merkle-roots)
            affected)
           :affected-targets affected)))

(defn remove-owner [fold-state contracts owner]
  (telemetry/measure :incremental-fold
                     #(remove-owner* fold-state contracts owner)))

(defn- add-contributions* [fold-state contracts additions]
  (let [existing (vals (get-in fold-state [:contributions :by-id]))
        duplicate (some #(when (get-in fold-state [:contributions :by-id
                                                   (:contribution/id %)])
                           (:contribution/id %))
                        additions)]
    (when duplicate
      (throw (ex-info "Contribution id already exists"
                      {:error/type :contribution/duplicate :id duplicate})))
    (let [all (concat existing additions)
          index (contribution-index all)
          affected (set (map :target additions))
          merkle-roots (reduce (fn [roots contribution]
                                 (update roots (:target contribution)
                                         #(merkle/assoc-leaf (or % merkle/empty-tree)
                                                             (:contribution/id contribution)
                                                             contribution)))
                               (:merkle-roots fold-state) additions)]
      (assoc (reduce
              (fn [state target-id]
                (let [contract (get contracts target-id)
                      target-additions (filter #(= target-id (:target %)) additions)
                      cache (or (get-in state [:fold-caches target-id])
                                (build-fold-cache contract
                                                  (keep (:by-id (:contributions state))
                                                        (get-in state [:contributions :by-target
                                                                       target-id] #{}))))
                      next-cache (reduce #(add-to-cache %1 contract %2)
                                         cache target-additions)]
                  (-> state
                      (assoc-in [:fold-caches target-id] next-cache)
                      (assoc-in [:target-roots target-id]
                                (cache-root target-id contract next-cache)))))
              (assoc fold-state :contributions index :merkle-roots merkle-roots)
              affected)
             :affected-targets affected))))

(defn add-contributions [fold-state contracts additions]
  (telemetry/measure :incremental-fold
                     #(add-contributions* fold-state contracts additions)))
