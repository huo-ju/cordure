(ns ca.jhuo.harness.coding
  "Coding tools are ordinary seed fragments: schemas and dispatch references
  are data; closures capture the workspace and command adapters."
  (:require [ca.jhuo.harness.command-tools :as commands]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.string :as str]))

(def ^:private text {:type "string"})
(def ^:private positive {:type "integer" :minimum 1})
(def ^:private nonnegative {:type "integer" :minimum 0})
(def ^:private boolean-schema {:type "boolean"})
(defn- object [properties required] (contracts/object-schema properties required))
(defn- array-of [item] {:type "array" :items item})
(def ^:private instruction (object {:path text :version text :content text} [:path :version :content]))
(def ^:private line-schema (object {:number positive :text text} [:number :text]))
(def ^:private window-properties {:lines (array-of line-schema) :total-lines nonnegative
                                 :truncated boolean-schema :next-offset nonnegative})
(def ^:private change (object {:line positive :old text :new text :truncated boolean-schema}
                             [:line :old :new :truncated]))
(def ^:private mutation-output
  (object {:path text :before-version text :version text :changes (array-of change)
           :status {:type "string" :enum ["applied" "reconciled"]}}
          [:path :before-version :version :changes :status]))
(def ^:private stream-schema (object {:text text :truncated boolean-schema} [:text :truncated]))

(def tool-contracts
  {"read"
   {:description "Read a workspace UTF-8 text file. Returns a version, line window and applicable AGENTS.md instructions. An absent file has version absent. Use next-offset to continue."
    :input-schema (object {:path text :offset positive :limit positive} [:path])
    :output-schema (object (merge window-properties {:path text :version text :instructions (array-of instruction)})
                           [:path :version :instructions :lines :total-lines :truncated :next-offset])}
   "glob"
   {:description "Find workspace files under path (a relative directory, default .) using *, ** and ? glob patterns, respecting ignore rules. Patterns without / match basenames. Results are relative paths. complete=false means the result limit was reached."
    :input-schema (object {:path text :pattern text :limit positive} [:pattern])
    :output-schema (object {:results (array-of text) :complete boolean-schema :total nonnegative} [:results :complete :total])}
   "grep"
   {:description "Search workspace text using ripgrep. path is a relative file or directory, default . for the workspace. literal=true disables regex syntax. Returns paths, line numbers and bounded previews; complete=false is not exhaustive."
    :input-schema (object {:path text :pattern text :literal boolean-schema :limit positive} [:pattern])
    :output-schema (object {:results (array-of (object {:path text :line positive :text text :truncated boolean-schema}
                                                       [:path :line :text :truncated]))
                            :complete boolean-schema :total nonnegative} [:results :complete :total])}
   "write"
   {:description "Create or replace one workspace text file. expected_version must be the version returned by read, or absent to create only. A stale version never overwrites the file."
    :input-schema (object {:path text :content text :expected_version text} [:path :content :expected_version])
    :output-schema mutation-output :recovery :reconcile}
   "edit"
   {:description "Apply unique non-overlapping literal replacements to one original file. Read first and copy its version into expected_version. Every edit must match; otherwise nothing is written."
    :input-schema (object {:path text :expected_version text
                           :edits {:type "array" :minItems 1 :maxItems 32
                                   :items (object {:old_text text :new_text text} [:old_text :new_text])}}
                          [:path :expected_version :edits])
    :output-schema mutation-output :recovery :reconcile}
   "exec"
   {:description "Execute argv in the isolated writable workspace, with an optional relative cwd and timeout_ms. Each exec gets a fresh /tmp; files there do not survive across exec calls. Create and consume /tmp fixtures within the same call. Workspace files persist. Normal process completion returns status=exited; exit_code=0 means success. Large output is retained for exec_output. Interrupted commands are never automatically restarted."
    :input-schema (object {:argv {:type "array" :minItems 1 :maxItems 128 :items text}
                           :cwd text :timeout_ms positive} [:argv])
    :output-schema (object {:execution_id text
                            :status {:type "string" :enum ["exited" "timeout" "cancelled" "output-limit"
                                                          "capture-error" "interrupted" "unknown"]}
                            :elapsed_ms nonnegative :exit_code {:type "integer"}
                            :stdout stream-schema :stderr stream-schema :output_complete boolean-schema
                            :recovered boolean-schema :reason text} [:execution_id :status :output_complete :recovered])
    :recovery :unknown}
   "exec_output"
   {:description "Read an existing command's stdout or stderr by execution_id. This only reads saved output; it never reruns the command. limit must be between 1 and 2000; omitting it uses 200. Use next-offset to continue."
    :input-schema (object {:execution_id text :stream {:type "string" :enum ["stdout" "stderr"]}
                           :offset positive :limit (assoc positive :maximum 2000)} [:execution_id])
    :output-schema (object (merge window-properties {:execution_id text :stream text :available boolean-schema
                                                     :settled boolean-schema :output_complete boolean-schema})
                           [:execution_id :stream :available])}})

(defn configure!
  "Resolve configuration once. Initial instructions are persisted so reopening
  with the same options cannot change the context of an old turn. saved must
  belong to the same canonical workspace."
  ([root options] (configure! root options nil))
  ([root options saved]
   (when-not (and (map? options) (every? #{:rg :limits :read-only-mounts} (keys options)))
     (workspace/fail! :coding/config))
   (when-not (and (map? (or (:limits options) {}))
                  (every? (set (concat (keys workspace/defaults) (keys commands/defaults))) (keys (:limits options))))
     (workspace/fail! :coding/config))
   (let [ws (workspace/open! root options)
         config (assoc options :rg (:rg ws))]
     (assoc config :initial-instructions
            (if (= config (dissoc saved :initial-instructions))
              (:initial-instructions saved)
              (workspace/instructions! ws "AGENTS.md"))))))

(defn open! [store {:keys [workspace coding]}]
  (when coding
    (let [ws (assoc (workspace/open! workspace coding) :initial-instructions (:initial-instructions coding))]
      {:workspace ws :commands (commands/open! ws store coding)})))

(def ^:private empty-program {:components {} :wiring {} :entries #{}})

(defn- fragment [id names adapters & [overrides]]
  {:plugin/id id :program empty-program :handlers {} :adapters adapters
   :contributions
   (into {} (map (fn [tool-name]
                   (let [key (keyword "coding" tool-name)
                         descriptor (merge (get tool-contracts tool-name) (get overrides tool-name))]
                     [key {:target :harness/tools
                           :value {:key tool-name
                                   :value (cond-> (assoc descriptor :adapter key :managed? true)
                                            (#{"write" "edit" "exec"} tool-name)
                                            (assoc :prepare-adapter (keyword "coding.prepare" tool-name)
                                                   :recover-adapter (keyword "coding.recover" tool-name)))}}])) names))})

(defn plugins [{:keys [workspace commands] :as runtime}]
  (when runtime
    [(fragment :seed/workspace ["read" "glob" "grep" "write" "edit"]
               {:coding/read (fn [{:keys [command context]}] (workspace/read! workspace (:arguments command) context))
                :coding/glob (fn [{:keys [command context]}] (workspace/search! workspace :glob (:arguments command) context))
                :coding/grep (fn [{:keys [command context]}] (workspace/search! workspace :grep (:arguments command) context))
                :coding.prepare/write (fn [{:keys [command context]}]
                                        (workspace/prepare-mutation! workspace :write (:arguments command) context))
                :coding.prepare/edit (fn [{:keys [command context]}]
                                       (workspace/prepare-mutation! workspace :edit (:arguments command) context))
                :coding/write (fn [{:keys [command context]}] (workspace/mutate! workspace (:tool/input command) context false))
                :coding/edit (fn [{:keys [command context]}] (workspace/mutate! workspace (:tool/input command) context false))
                :coding.recover/write (fn [{:keys [command context]}] (workspace/mutate! workspace (:tool/input command) context true))
                :coding.recover/edit (fn [{:keys [command context]}] (workspace/mutate! workspace (:tool/input command) context true))}
               (into {}
                     (for [[tool-name maximum default] [["read" :max-read-lines :read-lines]
                                                         ["glob" :max-search-results :search-results]
                                                         ["grep" :max-search-results :search-results]]]
                       [tool-name (-> (get tool-contracts tool-name)
                                      (assoc-in [:input-schema :properties :limit :maximum]
                                                (get-in workspace [:limits maximum]))
                                      (update :description str " limit must be between 1 and "
                                              (get-in workspace [:limits maximum])
                                              "; omitting it uses " (get-in workspace [:limits default]) "."))])))
     (fragment :seed/commands ["exec" "exec_output"]
               {:coding.prepare/exec (fn [{:keys [command context]}] (commands/prepare! commands command context))
                :coding/exec (fn [{:keys [command context]}] (commands/execute! commands command context))
                :coding.recover/exec (fn [{:keys [command context]}] (commands/recover! commands command context))
                :coding/exec_output (fn [{:keys [command context]}] (commands/output! commands (:arguments command) context))}
               {"exec" (-> (get tool-contracts "exec")
                           (assoc-in [:input-schema :properties :timeout_ms :maximum]
                                     (get-in commands [:limits :max-command-timeout-ms]))
                           (update :description str " timeout_ms must be between 1 and "
                                   (get-in commands [:limits :max-command-timeout-ms])
                                   "; omitting it uses " (get-in commands [:limits :command-timeout-ms]) "."))})
     {:plugin/id :seed/coding :program empty-program :handlers {} :adapters {}
      :contributions
      {:coding {:target :harness/prompt-sections
                :value (str "Develop code with read/glob/grep/write/edit/exec/exec_output. "
                            "Locate implementation and tests, read before editing, and follow applicable AGENTS.md instructions returned by read. "
                            "Preserve existing command behavior and API contracts while making focused changes. "
                            "After changing Clojure source, load the changed namespaces to catch syntax errors before expensive validation. "
                            "Use the project's documented test/lint commands. After the last code edit, run the full documented regression suite, inspect failures, and repair their causes before finishing. "
                            "A test run before a later code edit does not validate the final code. "
                            "Use the returned file version as expected_version. Re-read after a stale-version error. "
                            "An exec result with status unknown has an uncertain effect; inspect the workspace before issuing a new command. "
                            "Report actual modifications and test results. The workspace and toolchain are isolated; report missing dependencies. "
                            "Initial project instructions (a later read supplies updated instructions):\n"
                            (str/join "\n" (map #(str (:path %) "\n" (:content %)) (:initial-instructions workspace))))}}}]))
