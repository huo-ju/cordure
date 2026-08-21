(ns ca.jhuo.cordure.kernel.resource
  "On-demand borrower and resource liveness projections.")

(defn root-pin-counts [state]
  (let [generation-root-ids
        (mapcat (fn [[_ generation]]
                  (concat (map generation [:entrypoint-root :fact-root :workspace-root
                                           :policy-root :binding-root])
                          (vals (:state-roots generation))))
                (remove (fn [[_ generation]]
                          (= :released (:generation/status generation)))
                        (:generations state)))
        borrower-root-ids (mapcat :root-ids (filter #(= :live (:status %))
                                                    (vals (:borrowers state))))]
    (frequencies (remove nil? (concat generation-root-ids borrower-root-ids)))))

(defn borrowers-of [state resource-id]
  (set (for [[id borrower] (:borrowers state)
             :when (and (= :live (:status borrower))
                        (or (= resource-id (:generation/id borrower))
                            (= resource-id (:activation/id borrower))
                            (= resource-id (:parent borrower))
                            (contains? (:lease-ids borrower) resource-id)))] id)))

(defn borrow-graph [state]
  (reduce-kv
   (fn [index id borrower]
     (if (not= :live (:status borrower)) index
         (cond-> index
           (:generation/id borrower)
           (update-in [:generation (:generation/id borrower)] (fnil conj #{}) id)
           (:activation/id borrower)
           (update-in [:activation (:activation/id borrower)] (fnil conj #{}) id)
           (:parent borrower) (update-in [:parent (:parent borrower)] (fnil conj #{}) id)
           true (as-> value (reduce #(update-in %1 [:lease %2] (fnil conj #{}) id)
                                   value (:lease-ids borrower))))))
   {:generation {} :activation {} :lease {} :parent {}} (:borrowers state)))

(defn active-resource? [state resource-id]
  (or (= resource-id (:active-generation state))
      (= :active (get-in state [:generations resource-id :generation/status]))
      (some #(and (= :active (:generation/status %))
                  (or (contains? (:activation-ids %) resource-id)
                      (contains? (:lease-ids %) resource-id)))
            (vals (:generations state)))))

(defn dependents-of [state resource-id]
  (set (for [[lease-id lease] (:leases state)
             :when (and (not= lease-id resource-id)
                        (not (contains? #{:released :revoked} (:state lease)))
                        (contains? (or (:depends-on lease) #{}) resource-id))] lease-id)))

(defn recovery-in-progress? [state resource-id]
  (boolean (some #(and (= :live (:status %)) (= :recovery (:borrower/type %))
                       (or (= resource-id (:generation/id %))
                           (contains? (:lease-ids %) resource-id)))
                 (vals (:borrowers state)))))

(defn releasable? [state resource-id]
  (and (not (active-resource? state resource-id))
       (empty? (borrowers-of state resource-id))
       (empty? (dependents-of state resource-id))
       (not (recovery-in-progress? state resource-id))))
