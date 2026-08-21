(require '[ca.jhuo.cordure.journal :as journal]
         '[ca.jhuo.cordure.kernel :as kernel]
         '[clojure.java.io :as io]
         '[clojure.java.shell :as shell]
         '[clojure.set :as set]
         '[clojure.string :as str])

(def family-files
  ["src/ca/jhuo/cordure/kernel.clj"
   "src/ca/jhuo/cordure/kernel/broker.clj"
   "src/ca/jhuo/cordure/kernel/event_types.clj"
   "src/ca/jhuo/cordure/kernel/generation.clj"
   "src/ca/jhuo/cordure/kernel/generation_release.clj"
   "src/ca/jhuo/cordure/kernel/outbox.clj"
   "src/ca/jhuo/cordure/kernel/process_inspection.clj"
   "src/ca/jhuo/cordure/kernel/progress_timeout.clj"
   "src/ca/jhuo/cordure/kernel/recovery.clj"
   "src/ca/jhuo/cordure/kernel/resource.clj"
   "src/ca/jhuo/cordure/kernel/run_command.clj"
   "src/ca/jhuo/cordure/kernel/shared.clj"
   "src/ca/jhuo/cordure/progress_spec.clj"])

(defn fail! [message data]
  (binding [*out* *err*] (prn (assoc data :error message)))
  (System/exit 2))

(def actual-family-files
  (vec
   (concat ["src/ca/jhuo/cordure/kernel.clj"]
           (sort (map str (filter #(and (.isFile %)
                                        (str/ends-with? (.getName %) ".clj"))
                                  (file-seq (io/file "src/ca/jhuo/cordure/kernel")))))
           ["src/ca/jhuo/cordure/progress_spec.clj"])))

(when-not (= family-files actual-family-files)
  (fail! "Kernel family inventory drift"
         {:expected family-files :actual actual-family-files}))

(doseq [file family-files]
  (when-not (.isFile (io/file file))
    (fail! "Kernel family file is missing" {:file file}))
  (let [{:keys [exit err]} (shell/sh "git" "ls-files" "--error-unmatch" file)]
    (when-not (zero? exit)
      (fail! "Kernel family file is not tracked" {:file file :git/error err}))))

(let [{:keys [out]} (shell/sh "git" "ls-files" "--others" "--exclude-standard" "--" "src")]
  (when (seq (str/trim out))
    (fail! "Untracked source files exist" {:files (str/split-lines (str/trim out))})))

(defn file-lines [file]
  (str/split-lines (slurp file)))

(defn nonblank-code-line? [line]
  (let [value (str/trim line)]
    (and (seq value) (not (str/starts-with? value ";")))))

(defn top-level-spans [file]
  (let [reader (clojure.lang.LineNumberingPushbackReader. (io/reader file))
        forms (loop [result []]
                (let [form (read {:eof ::eof} reader)]
                  (if (= ::eof form) result (recur (conj result form)))))
        total (count (file-lines file))]
    (for [[form next-form] (map vector forms (concat (rest forms) [nil]))
          :when (and (seq? form) (contains? '#{defn defn- defmacro} (first form)))
          :let [start (:line (meta form))
                end (if next-form (dec (:line (meta next-form))) total)]]
      {:file file :name (str (second form)) :lines (inc (- end start))
       :start start :end end})))

(defn source-forms [file]
  (with-open [reader (clojure.lang.LineNumberingPushbackReader. (io/reader file))]
    (loop [forms []]
      (let [form (read {:eof ::eof} reader)]
        (if (= ::eof form) forms (recur (conj forms form)))))))

(defn definition-form [forms name]
  (some #(when (and (seq? %) (contains? '#{defn defn-} (first %))
                    (= name (second %))) %)
        forms))

(defn selector-case [form selector]
  (some #(when (and (seq? %) (= 'case (first %)) (= selector (second %))) %)
        (tree-seq coll? seq form)))

(defn case-selector-set [case-form]
  (let [clauses (drop 2 case-form)
        pairs (partition 2 (if (odd? (count clauses)) (butlast clauses) clauses))]
    (set (mapcat (fn [[selector _]]
                   (if (keyword? selector) [selector]
                       (filter keyword? selector)))
                 pairs))))

(def kernel-forms (source-forms "src/ca/jhuo/cordure/kernel.clj"))
(def routed-command-types
  (-> (definition-form kernel-forms 'decide)
      (selector-case '(:command/type command))
      case-selector-set))
(def application-command-types (set kernel/command-types))
(def trusted-command-types
  (set/difference routed-command-types application-command-types))

(when-not (empty? (set/intersection application-command-types trusted-command-types))
  (fail! "Application and trusted command inventories overlap"
         {:intersection (set/intersection application-command-types
                                          trusted-command-types)}))
(when-not (= routed-command-types
             (set/union application-command-types trusted-command-types))
  (fail! "Command inventories do not cover the top-level route"
         {:routed routed-command-types :application application-command-types
          :trusted trusted-command-types}))
(when-not (= 66 (count routed-command-types))
  (fail! "Routed command count drift" {:expected 66
                                         :actual (count routed-command-types)}))

(let [lines-by-file (into {} (map (juxt identity file-lines) family-files))
      all-text (str/join "\n" (map slurp family-files))
      file-metrics
      (mapv (fn [file]
              (let [lines (get lines-by-file file)]
                {:file file :lines (count lines)
                 :nonblank-code-lines (count (filter nonblank-code-line? lines))
                 :bytes (count (.getBytes (slurp file) "UTF-8"))
                 :words (count (re-seq #"\S+" (slurp file)))}))
            family-files)
      sum #(reduce + (map % file-metrics))
      invariants (set (map second (re-seq #":invariant\s+(:[^\s}\])]+)" all-text)))
      public-vars (ns-publics 'ca.jhuo.cordure.kernel)
      {:keys [out]} (shell/sh "git" "rev-parse" "HEAD")]
  (prn
   {:baseline/commit (str/trim out)
    :family/files family-files
    :family/file-metrics file-metrics
    :family/totals {:lines (sum :lines)
                    :nonblank-code-lines (sum :nonblank-code-lines)
                    :bytes (sum :bytes) :words (sum :words)}
    :top-level/largest
    (vec (take 5 (sort-by (juxt (comp - :lines) :file :start)
                               (mapcat top-level-spans family-files))))
    :kernel/api {:ns-publics (count public-vars)
                 :public-defns (count (filter (comp :arglists meta val) public-vars))}
    :kernel/command-inventory
    {:application-facing application-command-types
     :trusted/internal trusted-command-types
     :routed routed-command-types
     :application-trusted-intersection
     (set/intersection application-command-types trusted-command-types)}
    :kernel/contracts {:commands (count routed-command-types)
                       :application-commands (count application-command-types)
                       :trusted-commands (count trusted-command-types)
                       :events (count kernel/event-types)
                       :invariants (count invariants)
                       :state-slots (count (kernel/initial-state))
                       :checkpoint-schema kernel/checkpoint-schema-version
                       :journal-format journal/journal-format-version}}))

(shutdown-agents)
