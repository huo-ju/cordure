(ns ca.jhuo.harness.seed
  "The default Agent and authoring instructions are ordinary seed plugins."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.composition :as composition]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.tasks.dependencies :as dependencies]
            [ca.jhuo.harness.tasks.edn-config :as edn-config]))

(def empty-program {:components {} :wiring {} :entries #{}})
(def host {:program empty-program :handlers {} :contributions {} :adapters {}})

(def agent-plugin
  {:plugin/id :seed/agent
   :program {:components {:harness/agent {:handler :seed/advance}}
             :wiring {} :entries #{:harness/agent}}
   :handlers {:seed/advance agent/advance-handler}
   :contributions {} :adapters {}})

(def authoring-plugin
  {:plugin/id :seed/authoring :program empty-program :handlers {} :adapters {}
   :contributions
   {:instructions
    {:target :harness/prompt-sections
     :value (str "You can extend this Agent with persistent pure-checker, pure-tool or effect-tool packages. "
                 "runtime_inspect defaults to a concise catalog. For authoring select kind (pure-tool or effect-tool), or a trusted checker tool-name. "
                 "Request only the needed tool-names for exact input/output schemas. Avoid repeatedly fetching the full catalog. "
                 "A new pure-tool declares its own input-schema, output-schema and examples, with entry plugin/invoke. "
                 "Pure-tool installation validates protocol and author examples, not independent task correctness. Verify actual use separately. "
                 "An effect-tool uses entry plugin/step to compose declared and host-granted file, command or HTTP tools. "
                 "Each isolated step returns one call or a final output. Installation checks author traces with mock results; actual effects run only when the installed tool is called. "
                 "Effect steps and their results survive restart. If an effect outcome is unknown, inspect it before a new invocation. "
                 "Check candidate source early with plugin_manager check_source (entry, source); it loads code in the same isolated worker and returns compiler diagnostics without calling the entry. "
                 "Use that source check for candidate compilation instead of searching for an external development toolchain. "
                 "Then use plugin_manager save_package, validate_package, and install_package. Source checking is not installation approval. "
                 "A saved package is not installed; a rejected evaluation cannot be installed. "
                 "Installation continues the same task in a new turn with the accepted package. "
                 "Candidate code receives JSON data and must not access host resources. Checkers receive immutable file contents; generic tools receive the arguments you supply. "
                 "Inspect runtime and authoring before creating a missing capability; inspect the installed package before upgrading it. "
                 "Use the observed active revision for validation and installation. Never invent package or evaluation IDs. "
                 "Omit action arguments you do not use; do not send null placeholders. "
                 "After installation the host automatically continues the original task. Call the newly installed tool before your final answer. "
                 "When validation rejects a candidate, correct the saved source using the contract and bounded diagnostics, then save and validate a new package. "
                 "Use finite attempts, report failures, and never claim a task succeeded without tool evidence.")}}})

(defn catalog [plugins]
  (reduce composition/install-plugin composition/empty-catalog
          (concat [agent-plugin authoring-plugin dependencies/plugin edn-config/plugin] plugins)))

(defn task-registry []
  (tasks/registry (runtime/prepare-harness host (catalog []))))
