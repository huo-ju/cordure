(ns ca.jhuo.cordure.repository
  "Immutable in-memory Revision, Program and Build repository."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.program :as program]))

(defrecord Repository [revisions programs builds children])

(defn repository []
  (->Repository (atom {}) (atom {}) (atom {}) (atom {})))

(defn- immutable-put! [storage id value type]
  (swap! storage
         (fn [items]
           (if-let [old (get items id)]
             (if (= old value) items
                 (throw (ex-info "Content identity is immutable"
                                 {:error/type :repository/immutable :entity type :id id})))
             (assoc items id value))))
  id)

(defn store-program! [repository value]
  (canonical/assert-content-id! :program :program/id value)
  (immutable-put! (:programs repository) (:program/id value) value :program))

(defn- verified-read [storage id prefix id-key]
  (when-let [value (get @storage id)]
    (when-not (= id (get value id-key))
      (throw (ex-info "Repository key and embedded content id differ"
                      {:error/type :repository/key-mismatch :id id
                       :embedded-id (get value id-key)})))
    (canonical/assert-content-id! prefix id-key value)))

(defn read-program [repository id]
  (verified-read (:programs repository) id :program :program/id))

(defn store-build! [repository value]
  (canonical/assert-content-id! :build :build/id value)
  (when-not (read-program repository (:program/id value))
    (throw (ex-info "Build Program does not exist" {:error/type :repository/program-missing})))
  (immutable-put! (:builds repository) (:build/id value) value :build))

(defn read-build [repository id]
  (verified-read (:builds repository) id :build :build/id))

(defn store-revision! [repository value]
  (canonical/assert-content-id! :revision :revision/id value)
  (doseq [parent (:parents value)]
    (when-not (get @(:revisions repository) parent)
      (throw (ex-info "Revision parent does not exist"
                      {:error/type :revision/parent-missing :parent parent}))))
  (immutable-put! (:revisions repository) (:revision/id value) value :revision)
  (doseq [parent (:parents value)]
    (swap! (:children repository) update parent (fnil conj #{}) (:revision/id value)))
  (:revision/id value))

(defn read-revision [repository id]
  (verified-read (:revisions repository) id :revision :revision/id))
(defn list-parents [repository id] (:parents (read-revision repository id)))
(defn list-descendants [repository id]
  (loop [pending (seq (get @(:children repository) id #{})) descendants #{}]
    (if-let [child (first pending)]
      (if (contains? descendants child)
        (recur (next pending) descendants)
        (recur (concat (next pending) (get @(:children repository) child #{}))
               (conj descendants child)))
      descendants)))

(defn resolve-program [repository revision-id]
  (when-let [program-id (:program/id (read-revision repository revision-id))]
    (read-program repository program-id)))

(defn apply-revision-patch [repository catalog revision-id patches revision-data]
  (let [revision (read-revision repository revision-id)
        base (read-program repository (:program/id revision))
        patched (reduce program/apply-patch base patches)
        candidate (program/normalize-program catalog patched)
        next-revision (program/make-revision
                       (merge revision-data {:parents [revision-id]
                                             :patch patches
                                             :program/id (:program/id candidate)}))]
    (store-program! repository candidate)
    (store-revision! repository next-revision)
    {:program candidate :revision next-revision}))
