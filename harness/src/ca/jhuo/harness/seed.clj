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
     :value (str "You can extend this Agent with persistent pure checker packages. "
                 "Query runtime_inspect authoring for available task contracts; use tool-name to fetch one exact contract and template. "
                 "Use plugin_manager save_package, validate_package, then install_package. "
                 "A saved package is not installed; a rejected evaluation cannot be installed. "
                 "Installation continues the same task in a new turn with the accepted package. "
                 "Candidate code receives immutable file contents and must not access host resources. "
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
