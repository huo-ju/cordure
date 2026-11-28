(ns ca.jhuo.harness.inspection
  "Read-only authoring and runtime views of a captured installation."
  (:require [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.effect-tool :as effect-tool]
            [ca.jhuo.harness.effects :as effects]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.pure-tool :as pure-tool]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.tasks :as tasks]))

(defn- fail! [code & [data]]
  (throw (ex-info "Package management failed" (merge {:error/type code} data))))

(defn- pure-interfaces [bundle]
  (mapv
   (fn [id]
     (let [program (get-in bundle [:catalog :plugins id :program])]
       {:plugin-id id
        :entries (vec (sort-by pr-str (:entries program)))
        :components (mapv (fn [[id component]]
                            {:id id :handler (:handler component)
                             :requires (or (:requires component) {})
                             :provides (vec (sort-by pr-str (:provides component)))})
                          (sort-by (comp pr-str key) (:components program)))}))
   (get-in bundle [:catalog :order])))

(def ^:private tool-summary-keys
  [:description :package-id :plugin-id :contract-id :capabilities :kind :validation-level :effects])

(defn- inspect-tools [bundle names full?]
  (let [tools (get-in bundle [:runtime :root :harness/tools])]
    (when (and names (some #(not (contains? tools %)) names))
      (fail! :inspect/tool {:problems [{:path ["tool-names"] :code :unknown-tool}]}))
    (into (sorted-map)
          (map (fn [[name descriptor]]
                 [name (select-keys descriptor (cond-> tool-summary-keys
                                                full? (into [:input-schema :output-schema])))]))
          (if names (select-keys tools names) tools))))

(defn inspect
  ([manager bundle section] (inspect manager bundle section nil))
  ([manager bundle section tool-name] (inspect manager bundle section tool-name {}))
  ([manager bundle section tool-name {:keys [kind detail tool-names]}]
   (let [full? (= "full" detail)
         names (or tool-names (when tool-name [tool-name]))
         grants (dissoc (effects/public-grants (get-in manager [:config :effects]) bundle) :tools)]
     (case section
       "authoring"
       (let [registry (:task-registry manager)
             selected (get-in registry [:contracts tool-name])
             installed-kind (get-in bundle [:runtime :root :harness/tools tool-name :kind])
             known-kind (or (when selected "pure-checker") installed-kind)
             selected-kind (or kind known-kind (when tool-name "pure-tool"))
             _ (when (and kind (or selected installed-kind)
                          (not= kind known-kind))
                 (fail! :inspect/kind))
             guide (case selected-kind
                     "effect-tool" (assoc effect-tool/authoring :grants grants)
                     "pure-tool" pure-tool/authoring
                     "pure-checker" (if selected
                                      (assoc (tasks/public-contract registry selected)
                                             :kind "pure-checker" :entry "plugin/check")
                                      {:kind "pure-checker" :entry "plugin/check"
                                       :manifest-schema contracts/checker-manifest-schema
                                       :lookup "Choose a trusted tool-name from tasks for its exact contract."})
                     nil)
             result
             {:kinds ["pure-checker" "pure-tool" "effect-tool"]
              :lookup "Use kind to retrieve one complete authoring contract. Add tool-names for exact host input/output schemas. Use detail=full for the entire catalog."
              :management-actions (into (sorted-map) (map (fn [[action required]] [action {:required (mapv name required)}])) contracts/management-action-required)
              :source-check "check_source accepts entry and source; it checks loading in the isolated worker without calling the entry or granting installation eligibility."
              :rollback-scope "Specify plugin-id when more than one plugin is installed. Only that plugin is replaced from target-revision; all others remain current."
              :uninstall-scope "Remove a managed plugin from the current installation using plugin-id and expected-revision. Historical packages, pinned turns and continuations are retained. No files, commands or external effects are undone. Tool-scoped requirements must remain available; nonempty legacy candidate requirements prevent uninstall. Reinstallation requires fresh validation against the current revision."
              :tasks (mapv #(select-keys % [:id :tool-name :capabilities :required-capabilities])
                           (sort-by :tool-name (vals (:contracts registry))))}]
         (cond-> result
           guide (assoc :contract (cond-> guide tool-name (assoc :tool-name tool-name)))
           tool-names (assoc :tools (inspect-tools bundle tool-names true))
           full? (assoc :manifest-schema contracts/manifest-schema
                        :pure-tool pure-tool/authoring
                        :effect-tool (assoc effect-tool/authoring :grants grants)
                        :tools (inspect-tools bundle nil true))))
       "workspace" (cond-> {:allowed-paths (get-in manager [:config :allowed-paths])}
                     (:coding manager) (assoc :coding {:root (get-in manager [:config :workspace])
                                                      :tools (vec (sort (keys coding/tool-contracts)))}))
       "runtime"
       {:captured (select-keys bundle [:revision :bundle-id])
        :active (select-keys (store/active-installation (:store manager)) [:revision :bundle-id])
        :context (get-in manager [:config :context])
        :extensions ["pure-checker" "pure-tool" "effect-tool"]
        :interfaces (cond->> (pure-interfaces bundle) (not full?) (mapv #(dissoc % :components)))
        :effects grants
        :platform (when (:platform manager) (platform/info (:platform manager)))
        :lookup "The default is a tool directory. Use tool-name or tool-names for complete schemas; detail=full includes all schemas."
        :tools (inspect-tools bundle names (or full? (some? names)))}
       (fail! :inspect/section)))))

