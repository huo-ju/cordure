(ns kernel-round-3-characterization
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.set :as set]))

(def expected-evidence-id
  "kernel-round-3-characterization:sha256:033b54bbae05b48eb9117a86d793da54d6e2b0a78b05276ef04cfd04c034aeae")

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

(def baseline-commit "5b28d26a463364eb85087b89ee91cf7d4e4ea588")

(defn source-text [file]
  (let [{:keys [exit out err]}
        (shell/sh "git" "show" (str baseline-commit ":" file))]
    (when-not (zero? exit)
      (throw (ex-info "Cannot read round-3 baseline source"
                      {:file file :git/error err})))
    out))

(defn source-forms [file]
  (with-open [reader (clojure.lang.LineNumberingPushbackReader.
                      (io/reader (java.io.StringReader. (source-text file))))]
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

(defn case-branches [case-form]
  (let [clauses (drop 2 case-form)]
    (partition 2 (if (odd? (count clauses)) (butlast clauses) clauses))))

(defn selector-values [selector]
  (if (keyword? selector) [selector] (filter keyword? selector)))

(defn namespace-aliases [ns-form]
  (into {}
        (for [clause (drop 2 ns-form)
              :when (and (seq? clause) (= :require (first clause)))
              spec (rest clause)
              :when (vector? spec)
              :let [options (apply hash-map (rest spec))]
              :when (:as options)]
          [(:as options) (first spec)])))

(defn delegated-evolve [branch]
  (some #(when (and (seq? %) (symbol? (first %))
                    (= "evolve" (name (first %))) (namespace (first %)))
           (first %))
        (tree-seq coll? seq branch)))

(defn invariant-keywords [file]
  (set (map (comp keyword second)
            (re-seq #":invariant\s+:([^\s}\])]+)" (source-text file)))))

(let [forms (source-forms "src/ca/jhuo/cordure/kernel.clj")
      decide-case (-> (definition-form forms 'decide)
                      (selector-case '(:command/type command)))
      routed-commands (set (mapcat (comp selector-values first)
                                   (case-branches decide-case)))
      application-commands (set kernel/command-types)
      trusted-commands (set/difference routed-commands application-commands)
      evolve-case (-> (definition-form forms 'evolve-one)
                      (selector-case '(:event/type event)))
      event-owner-entries
      (mapcat (fn [[selector branch]]
                (let [owner (or (delegated-evolve branch) 'kernel/evolve-one)]
                  (map (fn [event-type] [event-type owner])
                       (selector-values selector))))
              (case-branches evolve-case))
      event-owners (into (sorted-map) event-owner-entries)
      invariant-owners
      (reduce (fn [owners file]
                (reduce #(update %1 %2 (fnil conj #{}) file)
                        owners (invariant-keywords file)))
              (sorted-map) family-files)
      invariant-matrix
      (into (sorted-map)
            (for [[invariant owners] invariant-owners]
              [invariant
               {:owner/files (vec (sort owners))
                :proof-obligation (keyword (or (namespace invariant) "kernel"))
                :mutation/family (keyword (or (namespace invariant) "kernel"))
                :contract :validity+diagnostic}]))
      semantic
      {:evidence/type :kernel-round-3-characterization
       :baseline/commit baseline-commit
       :contract :cordure/equivalence-v0.3
       :commands {:application-facing application-commands
                  :trusted/internal trusted-commands
                  :routed routed-commands
                  :intersection (set/intersection application-commands
                                                  trusted-commands)
                  :union-equals-routed?
                  (= routed-commands
                     (set/union application-commands trusted-commands))}
       :events {:journal-equals-kernel? (= journal/event-types kernel/event-types)
                :owners event-owners
                :exactly-once? (= (count event-owner-entries)
                                  (count event-owners)
                                  (count kernel/event-types))}
       :invariants {:historical/count 72
                    :current/count (count invariant-matrix)
                    :matrix invariant-matrix
                    :candidates
                    {:R3-D01 {:retained :generation/activation-closure
                              :removed :generation/manifest-consistency
                              :relation :strict-implication}
                     :R3-D02 {:retained :intent/authority
                              :removed :intent/grant-closure
                              :relation :live-path-implication}
                     :R3-D03 {:retained :process/receipt-owner-projection
                              :removed :process/duplicate-reverse-loops
                              :relation :condition-union}}}}
      report (canonical/with-content-id :kernel-round-3-characterization
                                        :evidence/id semantic)]
  (when-not (and (= 66 (count routed-commands))
                 (= 50 (count application-commands))
                 (= 16 (count trusted-commands))
                 (= 72 (count event-owners))
                 (= 72 (count invariant-matrix))
                 (empty? (get-in report [:commands :intersection]))
                 (get-in report [:commands :union-equals-routed?])
                 (get-in report [:events :journal-equals-kernel?])
                 (get-in report [:events :exactly-once?]))
    (binding [*out* *err*]
      (prn {:error "Kernel round-3 characterization contract drift"}))
    (System/exit 2))
  (prn report)
  (when (and expected-evidence-id
             (not= expected-evidence-id (:evidence/id report)))
    (binding [*out* *err*]
      (prn {:error "Kernel round-3 characterization drift"
            :expected expected-evidence-id :actual (:evidence/id report)}))
    (System/exit 2)))

(shutdown-agents)
