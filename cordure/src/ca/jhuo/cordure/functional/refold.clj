(ns ca.jhuo.cordure.functional.refold
  "Deterministically rebuild a Root from owner-indexed Contributions.")

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- id-order [value]
  (cond
    (keyword? value) [0 (or (namespace value) "") (name value)]
    (string? value) [1 "" value]
    :else [2 "" (pr-str value)]))

(defn- valid-id? [value]
  (or (keyword? value) (string? value)))

(defn- invalid! [path reason]
  (fail! "Invalid Refold input"
         {:error/type :refold/invalid
          :path path
          :reason reason}))

(defn- validate-target-specs! [target-specs]
  (when-not (map? target-specs)
    (invalid! [:targets] :expected-map))
  (when-not (every? keyword? (keys target-specs))
    (invalid! [:targets] :targets-must-be-keywords))
  (doseq [[target spec] (sort-by (comp id-order key) target-specs)]
    (when-not (and (map? spec)
                   (= #{:fold} (set (keys spec)))
                   (keyword? (:fold spec)))
      (invalid! [:targets target] :invalid-target-spec)))
  target-specs)

(defn- flatten-contributions [target-specs contributions]
  (when-not (map? contributions)
    (invalid! [:contributions] :expected-map))
  (when-not (every? valid-id? (keys contributions))
    (invalid! [:contributions] :owner-ids-must-be-keywords-or-strings))
  (reduce-kv
   (fn [records owner owned]
     (when-not (map? owned)
       (invalid! [:contributions owner] :expected-map))
     (when-not (every? valid-id? (keys owned))
       (invalid! [:contributions owner]
                 :contribution-ids-must-be-keywords-or-strings))
     (reduce
      (fn [records [contribution-id contribution]]
        (when-not (and (map? contribution)
                       (= #{:target :value} (set (keys contribution))))
          (invalid! [:contributions owner contribution-id]
                    :invalid-contribution))
        (let [target (:target contribution)]
          (when-not (keyword? target)
            (invalid! [:contributions owner contribution-id :target]
                      :target-must-be-keyword))
          (when-not (contains? target-specs target)
            (fail! "Contribution refers to an unknown target"
                   {:error/type :refold/target-missing
                    :target target
                    :owner owner
                    :contribution/id contribution-id}))
          (conj records
                {:owner owner
                 :contribution/id contribution-id
                 :target target
                 :value (:value contribution)})))
      records
      (sort-by (comp id-order key) owned)))
   []
   (into (sorted-map-by #(compare (id-order %1) (id-order %2))) contributions)))

(defn- contribution-order [{:keys [owner contribution/id]}]
  [(id-order owner) (id-order id)])

(defn- resolve-fold [fold-registry target fold-key]
  (if-not (contains? fold-registry fold-key)
    (fail! "Fold handler is missing from registry"
           {:error/type :refold/handler-missing
            :target target
            :fold fold-key})
    (let [fold-handler (get fold-registry fold-key)]
      (when (var? fold-handler)
        (fail! "Fold Var cannot pin a function version"
               {:error/type :refold/handler-not-pinned
                :target target
                :fold fold-key}))
      (when-not (ifn? fold-handler)
        (fail! "Fold registry value is not callable"
               {:error/type :refold/handler-not-callable
                :target target
                :fold fold-key}))
      fold-handler)))

(defn preflight-refold
  "Validate and order all Refold inputs without executing a fold handler.

  This implementation helper lets RuntimeBundle validation reuse the exact
  target, Contribution, registry, ordering, and Var-pinning rules."
  [target-specs fold-registry contributions]
  (validate-target-specs! target-specs)
  (when-not (map? fold-registry)
    (invalid! [:fold-registry] :expected-map))
  (let [records (flatten-contributions target-specs contributions)
        by-target (group-by :target records)]
    (mapv
     (fn [[target {:keys [fold]}]]
       (let [fold-handler (resolve-fold fold-registry target fold)
             ordered-records (vec (sort-by contribution-order
                                           (get by-target target [])))]
         {:target target
          :fold-handler fold-handler
          :contributions ordered-records}))
     (sort-by (comp id-order key) target-specs))))

(defn refold
  "Fully rebuild target results from Contributions on every call.

  Every declared target is invoked once, including targets with no records. Fold
  exceptions are deliberately not caught or wrapped."
  [target-specs fold-registry contributions]
  (reduce
   (fn [root {:keys [target fold-handler contributions]}]
     (assoc root target
            (fold-handler {:target target
                           :contributions contributions})))
   {}
   (preflight-refold target-specs fold-registry contributions)))

(defn ordered-vector
  "Built-in fold that returns contribution values in deterministic identity order."
  [{:keys [contributions]}]
  (mapv :value contributions))

(defn unique-map
  "Built-in fold for map-entry values `{:key k :value v}`.

  Duplicate keys are rejected instead of silently selecting a winner."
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
