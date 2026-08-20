(ns ca.jhuo.cordure.program
  "Code-as-data reader, normalization, validation and immutable identities."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.provider :as provider]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [ca.jhuo.cordure.telemetry :as telemetry]
            [sci.core :as sci]))

(def program-keys
  [:definitions :wiring :resources :scopes :policies :tests])

(def special-symbols
  '#{fn fn* let let* letfn if when when-not cond case do loop recur quote
     try catch finally throw and or -> ->> as-> some-> some->> for doseq})

(def core-symbols
  '#{+ - * / = not < <= > >= inc dec
     assoc assoc-in dissoc update update-in get get-in contains?
     conj disj into merge select-keys keys vals
     vector hash-map sorted-map set list first second rest next nth count empty?
     map mapv filter remove reduce keep some every? identity constantly comp partial
     str name keyword symbol pr-str
     nil? boolean? string? keyword? symbol? number? map? vector? set? sequential?})

(defn- catalog-symbols [catalog]
  (merge (into {} (map (fn [sym] [sym (symbol "clojure.core" (name sym))]))
               core-symbols)
         (into {}
               (keep (fn [[alias definition]]
                       (let [resolved (if (map? definition)
                                        (:symbol definition)
                                        definition)]
                         (when (symbol? resolved) [alias resolved]))))
               (:symbols catalog))))

(defn- binding-symbols [binding-form]
  (set (filter symbol? (tree-seq coll? seq binding-form))))

(declare qualify-form)

(defn- qualify-bindings [catalog bindings env]
  (loop [remaining (seq (partition 2 bindings))
         qualified []
         current-env env]
    (if-let [[binding value] (first remaining)]
      (recur (next remaining)
             (conj qualified binding (qualify-form catalog value current-env))
             (into current-env (binding-symbols binding)))
      [(vec qualified) current-env])))

(defn- qualify-fn [catalog form env]
  (let [[_ & tail] form
        [fn-name tail] (if (symbol? (first tail))
                         [(first tail) (next tail)]
                         [nil tail])
        env (cond-> env fn-name (conj fn-name))
        qualify-arity
        (fn [arity]
          (let [[params & body] arity
                body-env (into env (binding-symbols params))]
            (list* params (map #(qualify-form catalog % body-env) body))))
        body (if (vector? (first tail))
               (qualify-arity tail)
               (map qualify-arity tail))]
    (if fn-name
      (list* 'fn fn-name body)
      (cons 'fn body))))

(defn- qualify-comprehension-bindings [catalog bindings env]
  (loop [xs (seq bindings) result [] current-env env]
    (if-let [x (first xs)]
      (if (keyword? x)
        (let [expression (second xs)]
          (recur (nnext xs) (conj result x (qualify-form catalog expression current-env))
                 current-env))
        (let [expression (second xs)]
          (recur (nnext xs)
                 (conj result x (qualify-form catalog expression current-env))
                 (into current-env (binding-symbols x)))))
      [(vec result) current-env])))

(defn- qualify-letfn [catalog form env]
  (let [[_ bindings & body] form
        names (set (map first bindings))
        body-env (into env names)
        qualified-bindings
        (mapv (fn [binding]
                ;; Reuse fn's arity/local handling, then remove the synthetic fn.
                (apply list (rest (qualify-fn catalog (cons 'fn binding) body-env))))
              bindings)]
    (list* 'letfn qualified-bindings
           (map #(qualify-form catalog % body-env) body))))

(defn qualify-form
  "Resolves every global Program symbol without consulting host Namespace state.
   Special forms and lexical locals remain unqualified by definition."
  [catalog form env]
  (cond
    (symbol? form)
    (let [symbols (catalog-symbols catalog)]
      (cond
        (or (contains? special-symbols form) (contains? env form)) form
        (namespace form)
        (if (contains? (set (vals symbols)) form)
          form
          (throw (ex-info "Qualified Program symbol is not registered in the Catalog"
                          {:error/type :program/unresolved-symbol :symbol form})))
        (get symbols form) (get symbols form)
        :else (throw (ex-info "Program symbol is not registered in the Catalog"
                              {:error/type :program/unresolved-symbol :symbol form}))))

    (list? form)
    (let [op (first form)]
      (case op
        fn (qualify-fn catalog form env)
        fn* (qualify-fn catalog (cons 'fn (rest form)) env)
        letfn (qualify-letfn catalog form env)
        quote form
        (let [[_ bindings & body] form]
          (if (contains? '#{let let* loop} op)
            (let [[bindings body-env] (qualify-bindings catalog bindings env)]
              (list* op bindings (map #(qualify-form catalog % body-env) body)))
            (if (contains? '#{for doseq} op)
              (let [[bindings body-env]
                    (qualify-comprehension-bindings catalog bindings env)]
                (list* op bindings (map #(qualify-form catalog % body-env) body)))
              (apply list (map #(qualify-form catalog % env) form)))))))

    (map? form) (into (empty form) (map (fn [[k v]] [(qualify-form catalog k env)
                                                       (qualify-form catalog v env)])) form)
    (vector? form) (mapv #(qualify-form catalog % env) form)
    (set? form) (set (map #(qualify-form catalog % env) form))
    (seq? form) (doall (map #(qualify-form catalog % env) form))
    :else form))

(def node-defaults
  {:requires {} :provides {} :capabilities #{}
   :lifecycle-group nil :state-plan nil :recovery-mode nil})

(defn- explicit-defaults [catalog program]
  (let [program (merge (zipmap program-keys (repeat {}))
                       (:program-defaults catalog)
                       (select-keys program program-keys))]
    (update program :definitions
            (fn [definitions]
              (into {}
                    (map (fn [[id node]]
                           [id (merge node-defaults
                                      (get-in catalog [:node-defaults (:kind node)])
                                      node)]))
                    definitions)))))

(defn catalog-id [catalog]
  (canonical/content-id :catalog (dissoc catalog :catalog/id)))

(defn normalize-catalog [catalog]
  ;; Reader/compiler metadata on quoted macro templates is not semantic input.
  ;; Normalize it away before the strict deployment-data boundary.
  (let [_ (canonical/assert-inert-edn! catalog :catalog-source)
        catalog (canonical/canonical-value catalog)
        _ (canonical/assert-edn! (dissoc catalog :catalog/id) :catalog)
        computed (catalog-id catalog)]
    (when (and (contains? catalog :catalog/id)
               (not= computed (:catalog/id catalog)))
      (throw (ex-info "Declared Catalog id does not match canonical content"
                      {:error/type :catalog/id-mismatch
                       :expected computed :actual (:catalog/id catalog)})))
    (assoc catalog :catalog/id computed)))

(def forbidden-symbols
  '#{eval load load-file load-string require requiring-resolve resolve
     alter-var-root intern future future-call pmap
     clojure.core/eval clojure.core/load-string
     clojure.core/alter-var-root clojure.core/-new-var -new-var
     clojure.java.io/file clojure.java.shell/sh})

(defn host-symbol? [x]
  (and (symbol? x)
       (let [ns-part (namespace x)
             n (name x)]
         (or (contains? forbidden-symbols x)
             (str/starts-with? n ".")
             (= n "new")
             (and ns-part
                  (or (str/starts-with? ns-part "java.")
                      (str/starts-with? ns-part "javax.")
                      (str/starts-with? ns-part "clojure.java.")))))))

(defn assert-safe-form! [form]
  (walk/postwalk
   (fn [x]
     (when (host-symbol? x)
       (throw (ex-info "Host interop is forbidden in Program forms"
                       {:error/type :program/unsafe-symbol :symbol x})))
     x)
   form)
  form)

(defn read-program-form
  "Reads EDN without reader-eval or unregistered tagged literals."
  [catalog source]
  (let [registered (set (:tagged-literals catalog))
        normalize-tag (fn [tag value]
                        {:cordure/tag (keyword (str tag))
                         :cordure/value value})
        readers (merge {'uuid #(normalize-tag 'uuid %)
                        'inst #(normalize-tag 'inst %)}
                       (into {} (map (fn [tag] [tag #(normalize-tag tag %)]))
                             registered))
        form (edn/read-string {:readers readers
                               :default (fn [tag value]
                                          (if (contains? registered tag)
                                            (normalize-tag tag value)
                                            (throw
                                             (ex-info "Tagged literal is not registered"
                                                      {:error/type :reader/tagged-literal
                                                       :tag tag}))))}
                              source)]
    (assert-safe-form! form)))

(defn expand-catalog-macros
  "Expands deterministic data templates registered by the trusted Catalog.
   A macro entry is {:params [symbols...] :template form}; no host callback runs."
  [catalog form]
  (let [macros (:macros catalog {})]
    (loop [value form iteration 0]
      (when (> iteration 100)
        (throw (ex-info "Catalog macro expansion did not converge"
                        {:error/type :program/macro-expansion-limit})))
      (let [expanded
            (walk/postwalk
             (fn [node]
               (if (and (seq? node) (contains? macros (first node)))
                 (let [{:keys [params template]} (get macros (first node))
                       args (rest node)]
                   (when-not (= (count params) (count args))
                     (throw (ex-info "Catalog macro arity mismatch"
                                     {:error/type :program/macro-arity
                                      :macro (first node)})))
                   (let [bindings (zipmap params args)]
                     (walk/postwalk #(get bindings % %) template)))
                 node))
             value)]
        (if (= expanded value) expanded (recur expanded (inc iteration)))))))

(defn normalize-program [catalog program]
  (telemetry/measure
   :program-normalize
   #(let [_ (canonical/assert-inert-edn! program :program-source)
          catalog (normalize-catalog catalog)
          program (expand-catalog-macros catalog program)
          program (qualify-form catalog program #{})
          program (explicit-defaults catalog program)]
      (assert-safe-form! program)
      ;; qualify/list* and trusted macro expansion may construct Cons cells.
      ;; Convert those internally-created sequences to PersistentList only
      ;; after the external source passed the non-evaluating inert gate.
      (let [program (canonical/canonical-value program)]
      (canonical/assert-edn! program :program)
      (let [catalog-id (catalog-id catalog)
            semantic (-> (select-keys program program-keys)
                         (assoc :catalog/id catalog-id)
                         (assoc :canonicalizer/version canonical/canonicalizer-version)
                         canonical/canonical-value)]
        (assoc semantic :program/id
               (canonical/content-id :program semantic)))))))

(defn- dependency-edges [definitions wiring]
  (reduce-kv
   (fn [edges component-id {:keys [requires]}]
     (reduce-kv
      (fn [edges local-key _]
        (let [provider (get wiring (keyword (name component-id) (name local-key)))]
          (cond
            (nil? provider)
            (throw (ex-info "Required dependency has no wiring"
                            {:error/type :program/missing-wiring
                             :component component-id :dependency local-key}))

            (set? provider)
            (update edges component-id into provider)

            :else (update edges component-id (fnil conj #{}) provider))))
      edges requires))
   (zipmap (keys definitions) (repeat #{})) definitions))

(defn- assert-acyclic! [edges]
  (letfn [(visit [node visiting visited]
            (cond
              (contains? visiting node)
              (throw (ex-info "Program dependency graph contains a cycle"
                              {:error/type :program/dependency-cycle :node node}))
              (contains? visited node) visited
              :else
              (reduce (fn [seen child]
                        (if (contains? edges child)
                          (visit child (conj visiting node) seen)
                          seen))
                      (conj visited node) (get edges node))))]
    (reduce #(visit %2 #{} %1) #{} (keys edges))))

(defn- collapse-lifecycle-groups [definitions edges]
  (let [node-key (fn [id]
                   (if-let [group (get-in definitions [id :lifecycle-group])]
                     [:lifecycle-group group]
                     id))]
    (reduce-kv
     (fn [collapsed from tos]
       (let [from-key (node-key from)]
         (reduce (fn [result to]
                   (let [to-key (node-key to)]
                     (if (= from-key to-key)
                       result
                       (update result from-key (fnil conj #{}) to-key))))
                 (update collapsed from-key #(or % #{}))
                 tos)))
     {} edges)))

(defn validate-ir [catalog program]
  (when-not (= (catalog-id catalog) (:catalog/id program))
    (throw (ex-info "Program and Catalog ids differ"
                    {:error/type :program/catalog-mismatch})))
  (doseq [[component-id {:keys [kind state-schema state-plan]}]
          (:definitions program)]
    (when-not (contains? (or (:node-types catalog)
                             #{:value :fact-producer :reducer :process
                               :resource :switch :emission :legacy})
                         kind)
      (throw (ex-info "Unknown component node type"
                      {:error/type :program/unknown-kind
                       :component component-id :kind kind})))
    (when-let [schema (get (:schemas catalog) kind)]
      (cond
        (fn? schema)
        (when-not (schema (get-in program [:definitions component-id]))
          (throw (ex-info "Component does not satisfy its Catalog Schema"
                          {:error/type :program/schema :component component-id})))

        (map? schema)
        (let [node (get-in program [:definitions component-id])
              missing (set/difference (set (:required schema)) (set (keys node)))
              unknown (when-let [allowed (:allowed schema)]
                        (set/difference (set (keys node)) (set allowed)))]
          (when (seq missing)
            (throw (ex-info "Component is missing Catalog Schema fields"
                            {:error/type :program/schema-missing
                             :component component-id :missing missing})))
          (when (seq unknown)
            (throw (ex-info "Component has fields outside its Catalog Schema"
                            {:error/type :program/schema-unknown
                             :component component-id :unknown unknown}))))))
    (when (and state-schema (nil? state-plan))
      (throw (ex-info "Persistent component state requires a state plan"
                      {:error/type :program/missing-state-plan
                       :component component-id})))
    (when state-plan
      (let [required #{:state/domain :mode :schema :read-compat :write-compat
                       :migration :rollback-policy :fencing}
            missing (set/difference required (set (keys state-plan)))]
        (when (seq missing)
          (throw (ex-info "Persistent component State Plan is incomplete"
                          {:error/type :program/incomplete-state-plan
                           :component component-id :missing missing}))))))
  (let [edges (dependency-edges (:definitions program) (:wiring program))
        bindings (provider/compile-bindings (:definitions program) (:wiring program))]
    (doseq [[component-id node] (:definitions program)
            :when (:lifecycle-group node)]
      (when-not (every? #(contains? (:lifecycle-contract node) %)
                        [:prepare :health :drain :recovery])
        (throw (ex-info "Lifecycle Group member lacks its lifecycle contract"
                        {:error/type :program/lifecycle-contract
                         :component component-id}))))
    (assert-acyclic! (collapse-lifecycle-groups (:definitions program) edges))
  (doseq [[component-id node] (:definitions program)]
    (when-let [allowed (:allowed-capabilities catalog)]
      (when-not (set/subset? (set (:capabilities node)) (set allowed))
        (throw (ex-info "Component requests capabilities outside Catalog policy"
                        {:error/type :program/capability-escalation
                         :component component-id
                         :requested (:capabilities node)}))))
    (when (and (= :resource (:kind node))
               (:adapters catalog)
               (not (contains? (:adapters catalog) (:resource/type node))))
      (throw (ex-info "Resource type has no trusted Adapter"
                      {:error/type :program/adapter-missing
                       :component component-id :resource/type (:resource/type node)})))
    (when (and (contains? #{:resource :process :legacy} (:kind node))
               (:require-recovery-mode? catalog)
               (nil? (:recovery-mode node)))
      (throw (ex-info "Managed node lacks a recovery mode"
                      {:error/type :program/recovery-mode-missing
                       :component component-id})))
    (doseq [operation (:capabilities node)]
      (when (and (:candidate-policies catalog)
                 (nil? (get (:candidate-policies catalog) operation)))
        (throw (ex-info "Capability has no Candidate policy"
                        {:error/type :program/candidate-policy-missing
                         :component component-id :operation operation})))))
    {:ir/program-id (:program/id program)
     :ir/nodes (:definitions program)
     :ir/edges edges
     :ir/lifecycle-groups (group-by (comp :lifecycle-group val)
                                    (filter (comp :lifecycle-group val)
                                            (:definitions program)))
     :ir/bindings bindings
     :ir/roots (set (keys (:definitions program)))
     :ir/fact-plan (into {} (filter (comp #{:fact-producer} :kind val))
                         (:definitions program))
     :ir/resource-plan (:resources program)
     :ir/process-plan (into {} (filter (comp #{:process :legacy} :kind val))
                            (:definitions program))
     :ir/scope-plan (:scopes program)
     :ir/state-plan (into {} (keep (fn [[id node]]
                                     (when-let [plan (:state-plan node)] [id plan])))
                          (:definitions program))
     :ir/recovery-plan (into {} (keep (fn [[id node]]
                                        (when-let [mode (:recovery-mode node)]
                                          [id mode])))
                             (:definitions program))
     :ir/capability-plan (into {} (map (fn [[id node]]
                                         [id (or (:capabilities node) #{})]))
                               (:definitions program))
     :ir/candidate-policy (select-keys (:candidate-policies catalog)
                                       (mapcat :capabilities
                                               (vals (:definitions program))))}))

(defn- sci-validation-options [runtime-artifact]
  (let [namespaces (catalog-runtime/resolve-runtime-namespaces runtime-artifact)]
    {:classes {}
     :namespaces namespaces
     :deny '[eval load-string load-file slurp spit future pmap
             resolve requiring-resolve]}))

(defn build-artifact
  ([catalog ir target] (build-artifact catalog ir target {}))
  ([catalog ir target compiler-options]
   (telemetry/measure
    :generation-build
   #(let [runtime-artifact (catalog-runtime/runtime-artifact catalog)
          _ (catalog-runtime/resolve-runtime-namespaces runtime-artifact)
          function-artifacts
         (into {}
               (keep (fn [[component-id node]]
                       (when-let [form (:handler node)]
                         (try
                           (when-not (ifn? (sci/eval-string
                                            (pr-str form)
                                            (sci-validation-options runtime-artifact)))
                             (throw (ex-info "Handler does not compile to a function"
                                             {})))
                           (catch Exception error
                             (throw (ex-info "Program handler failed SCI compilation"
                                             {:error/type :program/compile
                                              :component component-id
                                              :message (.getMessage error)}
                                             error))))
                         [component-id
                          {:artifact/type :sci/form
                           :artifact/hash (canonical/content-id :function form)
                           :entrypoint form}])))
               (:ir/nodes ir))
         semantic {:program/id (:ir/program-id ir)
                   :compiler/version (:compiler/version catalog)
                   :catalog/id (catalog-id catalog)
                   :catalog (normalize-catalog catalog)
                   :catalog-runtime runtime-artifact
                   :target target
                   :compiler-options compiler-options
                   :artifact/format :cordure/sci-form-v1
                   :function-artifacts function-artifacts
                   :adapter-contracts (:adapter-contracts catalog)
                   :ir ir}]
       (assoc semantic :build/id (canonical/content-id :build semantic))))))

(defn impact-analysis [old-program new-program]
  (let [old-definitions (:definitions old-program)
        new-definitions (:definitions new-program)
        old-ids (set (keys old-definitions))
        new-ids (set (keys new-definitions))
        common (set/intersection old-ids new-ids)
        changed (set (filter #(not= (get old-definitions %)
                                    (get new-definitions %)) common))]
    {:components {:added (set/difference new-ids old-ids)
                  :removed (set/difference old-ids new-ids)
                  :changed changed}
     :wiring-changed? (not= (:wiring old-program) (:wiring new-program))
     :resources-changed? (not= (:resources old-program) (:resources new-program))
     :scopes-changed? (not= (:scopes old-program) (:scopes new-program))
     :capability-delta
     (into {} (keep (fn [id]
                      (let [before (set (get-in old-definitions [id :capabilities]))
                            after (set (get-in new-definitions [id :capabilities]))]
                        (when-not (= before after)
                          [id {:added (set/difference after before)
                               :removed (set/difference before after)}])))
                    (set/union old-ids new-ids)))
     :state-delta
     (into {} (keep (fn [id]
                      (let [before (get-in old-definitions [id :state-plan])
                            after (get-in new-definitions [id :state-plan])]
                        (when-not (= before after) [id {:before before :after after}])))
                    (set/union old-ids new-ids)))}))

(defn make-revision [{:keys [parents patch author created-at] :as revision}]
  (let [semantic {:parents (vec parents)
                  :patch (vec patch)
                  :author author
                  :proposal/id (:proposal/id revision)
                  :created-at created-at
                  :program/id (:program/id revision)}]
    (assoc semantic :revision/id (canonical/content-id :revision semantic))))

(defn- value-at [data path]
  (get-in data path ::missing))

(defn apply-patch [program {:keys [op path expected-hash value]}]
  (let [current (value-at program path)]
    (when (and expected-hash
               (not= expected-hash
                     (when-not (= current ::missing) (canonical/sha256 current))))
      (throw (ex-info "Patch was based on stale program content"
                      {:error/type :patch/stale :path path})))
    (assert-safe-form! value)
    (case op
      :add (do
             (when-not (= current ::missing)
               (throw (ex-info "Patch add target already exists"
                               {:error/type :patch/already-exists :path path})))
             (assoc-in program path value))
      :replace (do
                 (when (= current ::missing)
                   (throw (ex-info "Patch replace target is missing"
                                   {:error/type :patch/missing :path path})))
                 (assoc-in program path value))
      :remove (do
                (when (= current ::missing)
                  (throw (ex-info "Patch remove target is missing"
                                  {:error/type :patch/missing :path path})))
                (update-in program (butlast path) dissoc (last path)))
      (throw (ex-info "Unknown patch operation"
                      {:error/type :patch/unknown-op :op op})))))
