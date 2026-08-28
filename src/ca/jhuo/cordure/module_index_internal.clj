(ns ca.jhuo.cordure.module-index-internal
  "Internal proof transport between exact Module event evolution and its
   runtime-only active index. This namespace is not a caller-facing cache API."
  (:require [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.module-runtime :as module-runtime]))

(def ^:private capacity 16)

(defn- affected-instance-ids [event]
  (case (:event/type event)
    :module/installed #{(get-in event [:module/record :module/instance-id])}
    :module/emitted #{(:module/instance-id event)}
    :module/upgraded #{(:module/instance-id event)
                       (get-in event [:module/record :module/instance-id])}
    :module/retired #{(:module/instance-id event)}
    :module/borrower-updated #{}
    :module/notification-failed #{(:module/instance-id event)}
    :progress/timed-out #{(first (:id event))}
    (throw (ex-info "Event cannot advance the Module active index"
                    {:error/type :module/active-index-event
                     :event/type (:event/type event)}))))

(defn advance-validated!
  "Validates the concrete record delta admitted by one exact Module event.
   Prior validation alone is never accepted as proof for a caller-supplied
   successor map."
  [context prior-modules modules instance-ids event]
  (checkpoint-schema/assert-runtime-context! context)
  (let [index (:module-active-index context)
        active-ids (vec (sort-by pr-str (set instance-ids)))
        affected (affected-instance-ids event)]
    (locking index
      (let [prior @index
            prior-entry
            (some #(when (identical? prior-modules (:modules %)) %)
                  (:entries prior))]
        (if (true? (:records-validated? prior-entry))
          (let [expected-modules
                (reduce
                 (fn [expected instance-id]
                   (if (contains? modules instance-id)
                     (assoc expected instance-id (get modules instance-id))
                     (dissoc expected instance-id)))
                 prior-modules affected)
                _ (when-not (= expected-modules modules)
                    (throw
                     (ex-info
                      "Module container differs outside the admitted event delta"
                      {:error/type :module/active-index-delta
                       :event/type (:event/type event)
                       :affected affected})))
                _ (doseq [instance-id affected
                          :let [record (get modules instance-id)]
                          :when record]
                    (module-runtime/assert-module-record! record)
                    (when-let [host (:module-host context)]
                      (module-runtime/assert-installed-record! host record))
                    (when (:module/transfer-manifest record)
                      (checkpoint-schema/assert-module-transfer-record!
                       context modules instance-id)))
                derived-active
                (->> (into
                      (reduce disj
                              (set (:active-instance-ids prior-entry))
                              affected)
                      (for [instance-id affected
                            :when (= :active
                                     (get-in modules
                                             [instance-id :module/status]))]
                        instance-id))
                     (sort-by pr-str) vec)
                _ (when-not (= derived-active active-ids)
                    (throw
                     (ex-info "Active IDs differ from the admitted event delta"
                              {:error/type :module/active-index-delta
                               :expected derived-active :actual active-ids})))
                entries
                (->> (concat
                      (remove #(identical? modules (:modules %))
                              (:entries prior))
                      [{:modules modules
                        :active-instance-ids active-ids
                        :records-validated? true}])
                     (take-last capacity)
                     vec)]
            (reset! index {:entries entries
                           :full-scan-count (:full-scan-count prior 0)}))
          (let [validated
                (checkpoint-schema/validated-active-module-instance-ids
                 context modules)]
            (when-not (= active-ids validated)
              (throw (ex-info
                      "Active Module set differs from validated event State"
                      {:error/type :module/active-index
                       :expected validated :actual active-ids}))))))))
  context)
