(ns ca.jhuo.cordure.provider
  "Build-time provider wiring, scope resolution and immutable Stable Broker routes."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.root :as root]
            [clojure.set :as set]))

(defn readiness-receipt
  "Creates content-addressed evidence that a provider Lease passed its pinned
   interface/health contract. Observation data must be canonical EDN."
  [lease-id contract-id observation]
  (canonical/with-content-id
   :readiness-receipt :readiness/receipt-id
   {:lease/id lease-id :contract/id contract-id :status :ready
    :observation observation}))

(defn record-readiness! [runtime receipt request-key]
  (coordinator/submit-command!
   runtime {:command/type :lease/readiness-record
            :lease/id (:lease/id receipt) :receipt receipt}
   request-key))

(defn interface-compatible? [required provided]
  (and (= (:interface/id required) (:interface/id provided))
       (let [provided-version (or (:interface/version provided) 0)
             minimum (or (:version/min required) (:interface/version required) 0)
             maximum (or (:version/max required) Long/MAX_VALUE)]
         (<= minimum provided-version maximum))
       (or (nil? (:schema-hash required))
           (= (:schema-hash required) (:schema-hash provided)))))

(defn- binding-providers [binding]
  (if (= :many (:selection binding))
    (map :provider (:providers binding))
    (some-> (:provider binding) vector)))

(defn- assert-acyclic-bindings! [definitions bindings]
  (let [graph (reduce-kv
               (fn [result [consumer-id _] binding]
                 (update result consumer-id (fnil into #{})
                         (binding-providers binding)))
               (zipmap (keys definitions) (repeat #{}))
               bindings)]
    (letfn [(visit [node temporary permanent path]
              (cond
                (contains? permanent node) [temporary permanent]
                (contains? temporary node)
                (throw (ex-info "Provider dependency graph contains a cycle"
                                {:error/type :binding/dependency-cycle
                                 :cycle (conj (vec (drop-while #(not= node %) path))
                                              node)}))
                :else
                (let [[temporary permanent]
                      (reduce (fn [[t p] dependency]
                                (visit dependency t p (conj path node)))
                              [(conj temporary node) permanent]
                              (sort-by pr-str (get graph node #{})))]
                  [(disj temporary node) (conj permanent node)])))]
      (reduce (fn [[temporary permanent] node]
                (visit node temporary permanent []))
              [#{} #{}] (sort-by pr-str (keys graph))))
    bindings))

(defn compile-bindings [definitions wiring]
  (let [bindings
        (into {}
              (mapcat
               (fn [[consumer-id consumer]]
                 (for [[dependency required] (:requires consumer)]
                   (let [wire-key (keyword (name consumer-id) (name dependency))
                         wired (get wiring wire-key)
                         provider-ids (cond
                                        (set? wired) (sort-by pr-str wired)
                                        (nil? wired) []
                                        :else [wired])
                         resolved
                         (mapv (fn [provider-id]
                                 (let [provider (get definitions provider-id)
                                       provided (get-in provider [:provides dependency])]
                                   (when-not provider
                                     (throw (ex-info "Wired provider does not exist"
                                                     {:error/type :binding/provider-missing
                                                      :consumer consumer-id
                                                      :dependency dependency
                                                      :provider provider-id})))
                                   (when-not provided
                                     (throw (ex-info "Provider does not declare the interface"
                                                     {:error/type :binding/provider-not-total
                                                      :consumer consumer-id
                                                      :dependency dependency
                                                      :provider provider-id})))
                                   (when (and (map? required) (map? provided)
                                              (not (interface-compatible? required
                                                                          provided)))
                                     (throw (ex-info "Provider interface is incompatible"
                                                     {:error/type :binding/incompatible
                                                      :consumer consumer-id
                                                      :provider provider-id})))
                                   {:provider provider-id :interface provided}))
                               provider-ids)
                         selection (if (map? required)
                                     (:selection required :one) :one)]
                     (when (and (empty? resolved)
                                (not (and (map? required) (:optional? required))))
                       (throw (ex-info "Wired provider does not exist"
                                       {:error/type :binding/provider-missing
                                        :consumer consumer-id
                                        :dependency dependency})))
                     (when (and (= :one selection) (> (count resolved) 1))
                       (throw (ex-info "Single-selection dependency has multiple providers"
                                       {:error/type :binding/selection
                                        :consumer consumer-id
                                        :dependency dependency})))
                     [[consumer-id dependency]
                      (merge {:consumer consumer-id :dependency dependency
                              :selection selection}
                             (if (= :many selection)
                               {:providers resolved}
                               (or (first resolved)
                                   {:provider nil :interface nil})))])))
               definitions))]
    (assert-acyclic-bindings! definitions bindings)))

(defn scope-prefixes [scope]
  (let [prefixes (mapv #(subvec (vec scope) 0 %) (range (count scope) 0 -1))]
    (cond-> prefixes
      (not (some #{[:global]} prefixes)) (conj [:global]))))

(defn resolve-scope [providers scope strategy]
  (case strategy
    :exact (get providers scope)
    :global-only (get providers [:global])
    :nearest (some #(get providers %) (scope-prefixes scope))
    :explicit (get providers scope)
    (throw (ex-info "Unknown scope strategy" {:error/type :scope/strategy}))))

(defn tighten-policy
  "Inner policies may only intersect permissions granted by outer scopes."
  [outer inner]
  (reduce-kv
   (fn [result key outer-value]
     (if-not (contains? inner key)
       (assoc result key outer-value)
       (let [inner-value (get inner key)
             attenuated (cond
                          (and (set? outer-value) (set? inner-value))
                          (set/intersection outer-value inner-value)

                          (and (map? outer-value) (map? inner-value))
                          (tighten-policy outer-value inner-value)

                          (and (boolean? outer-value) (boolean? inner-value))
                          (and outer-value inner-value)

                          (and (number? outer-value) (number? inner-value))
                          (min outer-value inner-value)

                          (= outer-value inner-value) outer-value
                          :else outer-value)]
         (assoc result key attenuated))))
   {} outer))

(defn broker-root [routes]
  (root/make-root :broker/routes :broker/v1
                  (into (sorted-map) routes)))

(defn update-broker [current-route-root operation provider-id route]
  (let [routes (:root/content current-route-root)
        next-routes (case operation
                      :add (assoc routes provider-id route)
                      :remove (dissoc routes provider-id)
                      :weight (assoc-in routes [provider-id :weight] (:weight route)))]
    (root/make-root :broker/routes :broker/v1 next-routes
                    [(:root/id current-route-root)])))

(defn publish-durable-route!
  "Publishes an immutable Route Root through the Coordinator linearization point."
  [runtime broker-id generation-id activation-id route-root lease-ids request-key]
  (let [state (coordinator/read-kernel-state runtime)
        revision-head (get-in state [:broker-revision-heads broker-id])]
    (coordinator/submit-command!
     runtime {:command/type :broker/publish-route :broker/id broker-id
              :expected-revision/id revision-head
              :route {:root/id (:root/id route-root)
                      :generation/id generation-id
                      :activation/id activation-id
                      :lease-ids (set lease-ids)
                      :routes (:root/content route-root)}}
     request-key)))

(defn delete-durable-route!
  "Deletes the current route while advancing the durable revision chain."
  [runtime broker-id reason request-key]
  (let [revision-head (get-in (coordinator/read-kernel-state runtime)
                              [:broker-revision-heads broker-id])]
    (coordinator/submit-command!
     runtime {:command/type :broker/delete-route :broker/id broker-id
              :expected-revision/id revision-head :reason reason}
     request-key)))

(defn- route-lease-ids [routes]
  (set (map (fn [[provider-id route]]
              (or (:lease/id route) provider-id))
            routes)))

(defn apply-route-operation
  "Applies a semantic route operation to the latest immutable Route Root. A
   switch is one operation so it cannot expose the remove/add intermediate."
  [current-route-root operation-spec]
  (let [operation (:operation operation-spec)
        provider-id (:provider/id operation-spec)
        failed-provider-id (:failed-provider/id operation-spec)
        replacement-provider-id (:replacement-provider/id operation-spec)
        route (:route operation-spec)
        replacement-route (:replacement-route operation-spec)
        routes (:root/content current-route-root)
        next-routes
        (case operation
          :add (assoc routes provider-id route)
          :remove (dissoc routes provider-id)
          :weight (assoc-in routes [provider-id :weight] (:weight route))
          :switch (cond-> (dissoc routes failed-provider-id)
                    replacement-provider-id
                    (assoc replacement-provider-id replacement-route))
          (throw (ex-info "Unknown durable Broker route operation"
                          {:error/type :broker/operation
                           :operation operation})))]
    (root/make-root :broker/routes :broker/v1 next-routes
                    (cond-> [] (:root/id current-route-root)
                      (conj (:root/id current-route-root))))))

(defn apply-durable-route-operation!
  "Linearizable semantic route update. A root conflict rereads the latest
   durable route and recomputes the operation, preventing lost independent
   updates. Generation/Activation default to the current route but must be
   supplied when creating a broker route."
  [runtime broker-id operation target request-prefix]
  (loop [attempt 1]
    (let [current (get-in (coordinator/read-kernel-state runtime)
                          [:broker-routes broker-id])
          ;; Only the durable identity/content are inputs to the next immutable
          ;; root. The earlier root need not be present in this process.
          base (if current
                 {:root/type :broker/routes :root/schema :broker/v1
                  :root/content (:routes current) :root/parents []
                  :root/id (:root/id current)}
                 (broker-root {}))
          next-root (apply-route-operation base operation)
          generation-id (or (:generation/id target) (:generation/id current))
          activation-id (or (:activation/id target) (:activation/id current))]
      (when-not (and generation-id activation-id)
        (throw (ex-info "Initial Broker route needs Generation and Activation"
                        {:error/type :broker/route-owner-missing
                         :broker/id broker-id})))
      (let [outcome
            (try
              (publish-durable-route!
               runtime broker-id generation-id activation-id next-root
               (route-lease-ids (:root/content next-root))
               (str request-prefix ":attempt:" attempt))
              (catch clojure.lang.ExceptionInfo error
                (if (= :broker/revision-conflict (:error/type (ex-data error)))
                  ::conflict
                  (throw error))))]
        (if (= ::conflict outcome)
          (recur (inc attempt))
          outcome)))))

(defn begin-routed-request!
  [runtime broker-id request-id lease-id request-key]
  (coordinator/submit-command!
   runtime {:command/type :broker/request-begin :broker/id broker-id
            :request/id request-id :lease/id lease-id}
   request-key))

(defn complete-routed-request!
  [runtime request-id result request-key]
  (coordinator/submit-command!
   runtime {:command/type :broker/request-complete
            :request/id request-id :result result}
   request-key))

(defn select-route
  ([route-root key] (select-route route-root key {:strategy :weighted}))
  ([route-root key {:keys [strategy target canary-percent]
                    :or {strategy :weighted}}]
   (let [routes (vec (:root/content route-root))
         stable-key (Long/parseLong (subs (canonical/sha256 key) 0 15) 16)
         stable-slot #(mod stable-key %)]
     (when (seq routes)
       (case strategy
         :explicit (some (fn [[id route]] (when (= id target) [id route])) routes)
         :least-loaded (first (sort-by (fn [[id route]]
                                        [(or (:load route) 0) (pr-str id)])
                                      routes))
         :round-robin (nth routes (stable-slot (count routes)))
         :canary (let [canaries (filterv (comp true? :canary val) routes)
                       stable (filterv (comp not :canary val) routes)
                       canary? (< (stable-slot 100) (or canary-percent 0))
                       pool (if (and canary? (seq canaries)) canaries stable)]
                   (when (seq pool) (nth pool (stable-slot (count pool)))))
         :weighted
         (let [total (reduce + (map #(max 1 (or (:weight (val %)) 1)) routes))
               slot (stable-slot total)]
           (loop [n slot [[id route] & more] routes]
             (let [weight (max 1 (or (:weight route) 1))]
               (if (< n weight) [id route] (recur (- n weight) more)))))
         (throw (ex-info "Unknown broker route strategy"
                         {:error/type :broker/strategy :strategy strategy})))))))

(defn lease-compatible?
  ([lease spec]
   (and (= (:share-key lease) (:share-key spec))
        (= (:contract-hash lease) (:contract-hash spec))
        (= (:spec-hash lease) (:spec-hash spec))
        (not (contains? #{:released :failed :revoked} (:state lease)))))
  ([boundary lease spec]
   (let [contract (adapter/observation-contract boundary)]
     (and (lease-compatible? lease spec)
          (adapter/equivalent? boundary lease spec contract)))))
