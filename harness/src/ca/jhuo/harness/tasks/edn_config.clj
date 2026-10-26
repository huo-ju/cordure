(ns ca.jhuo.harness.tasks.edn-config
  "Host-owned EDN configuration contract and literal evaluation answers."
  (:require [ca.jhuo.harness.assessment :as assessment]
            [ca.jhuo.harness.contracts :as contracts]))

(def contract-id "edn-config-v1")
(def value-types ["any" "string" "integer" "number" "boolean" "map" "vector"
                  "list" "set" "keyword" "symbol" "nil"])
(def key-path {:type "array" :minItems 1 :maxItems 16
              :items {:type "string" :minLength 1 :maxLength 100}})
(def output-schema
  (contracts/object-schema
   {:issues {:type "array"
             :items (contracts/object-schema
                     {:file contracts/text-schema :path key-path
                      :code {:type "string" :enum ["missing-key" "type-mismatch"]}}
                     [:file :path :code])}
    :errors {:type "array"
             :items (contracts/object-schema
                     {:file contracts/text-schema
                      :code {:type "string" :enum ["invalid-edn" "not-map" "unsupported-file"]}}
                     [:file :code])}}
   [:issues]))

(defn schemas [capabilities]
  (let [rules {:type "array" :maxItems 128
               :items (contracts/object-schema
                       {:path key-path :type {:type "string" :enum (if (some #{"value-types"} capabilities)
                                                                      value-types ["any"])}}
                       [:path :type])}]
    {:tool-input (contracts/object-schema
                  {:paths {:type "array" :items contracts/text-schema :maxItems 256} :rules rules}
                  [:paths :rules])
     :worker-input (contracts/object-schema
                    {:files {:type "array" :items contracts/file-schema :maxItems 256} :rules rules}
                    [:files :rules])
     :worker-output output-schema}))

(def authoring
  {:format 1 :kind "pure-checker" :entry "plugin/check" :source-file "plugin.clj"
   :dependencies ["clojure.core" "clojure.edn" "clojure.string" "clojure.set"]
   :clojure-input "Keyword map keys. Rule path elements and rule type names remain strings."
   :public-example
   {:call "(plugin/check {:files [{:path \"deps.edn\" :content \"{:paths [\\\"src\\\"]}\"}] :rules [{:path [\"paths\"] :type \"vector\"} {:path [\"deps\"] :type \"map\"}]})"
    :returns "{:issues [{:file \"deps.edn\" :path [\"deps\"] :code \"missing-key\"}]}"}
   :semantics
   ["Read exactly one EDN value with clojure.edn/read. Use an EOF sentinel to reject empty input or any trailing second value. Comments and commas are allowed. Never eval input."
    "Reject all tagged literals, including #inst and #uuid; supply rejecting readers for both built-in tags and a rejecting default. Reader evaluation, reader conditionals, malformed input and duplicate map keys are invalid-edn. A valid single non-map value is not-map."
    "Only .edn file names are supported; other extensions are unsupported-file. Parse all files in path order. If any file fails, return issues [] plus all errors sorted by file then code."
    "Each rule path is a nonempty vector of keyword names without leading colons, for example [\"aliases\" \"test\" \"extra-paths\"]. Convert each string to a keyword, including namespaced keys such as \"service/port\". Traverse maps only. String keys do not match keyword keys."
    "Every rule requires its path to exist. Use contains? so a present nil value is not mistaken for absence. An absent key or a non-map intermediate value produces one missing-key issue."
    "With required-keys only, each rule type is any. With value-types, accept any, string, integer, number, boolean, map, vector, list, set, keyword, symbol or nil. These use the corresponding clojure.core predicates; any imposes no type check."
    "For a present path with the wrong type, return type-mismatch. Deduplicate issues by file/path/code, then sort by file, path, code. Compare paths element by element using string comparison; when one is a prefix of the other, the shorter path comes first. For example [\"service\" \"port\"] precedes [\"version\"]. Clojure compare on vectors orders by length first and does not implement this contract. A missing path produces only missing-key."
    "Return issues (possibly empty). An absent errors field and an empty errors array are equivalent. Return no parsed EDN values, opaque objects or extra fields."
    "Use a stable plugin-id for upgrades. Keep required-keys when adding value-types. An upgrade is validated against both old and new capabilities."
    "Candidate source must be self contained. You receive immutable contents; do not read the workspace, load other packages or call the network."
    "On rejection, inspect your source and bounded diagnostics, correct the source, and validate again. Check that the namespace loads before submitting. Hidden expected answers are never supplied."]
   :template "(ns plugin (:require [clojure.edn :as edn]))\n(defn check [{:keys [files rules]}]\n  ;; Implement this contract.\n  {:issues []})\n"
   :note "The incomplete template will not pass evaluation."})

(defn- case-value [id content rules expected]
  {:id id :input {:files [{:path "config.edn" :content content}] :rules rules} :expected expected})
(defn- rule [path type] {:path path :type type})
(defn- issue [path code] {:file "config.edn" :path path :code code})
(defn- error-case [id content code]
  (case-value id content [] {:issues [] :errors [{:file "config.edn" :code code}]}))

(def base-cases
  [(case-value "keys/present" ";comment\n{:paths [\"src\"], :deps {}}"
               [(rule ["paths"] "any") (rule ["deps"] "any")] {:issues []})
   (case-value "keys/missing" "{:paths []}" [(rule ["deps"] "any")]
               {:issues [(issue ["deps"] "missing-key")]})
   (case-value "keys/nested-nil" "{:a {:b nil} :service/port 80}"
               [(rule ["a" "b"] "any") (rule ["service/port"] "any")] {:issues []})
   (case-value "keys/intermediate" "{:a 1, \"b\" 2}"
               [(rule ["b"] "any") (rule ["a" "c"] "any") (rule ["b"] "any")]
               {:issues [(issue ["a" "c"] "missing-key") (issue ["b"] "missing-key")]})
   (error-case "reader/empty" "; only comment" "invalid-edn")
   (error-case "reader/trailing" "{} {}" "invalid-edn")
   (error-case "reader/malformed" "{:a" "invalid-edn")
   (error-case "reader/duplicate" "{:a 1 :a 2}" "invalid-edn")
   (error-case "reader/eval" "#=(System/exit 7)" "invalid-edn")
   (error-case "reader/unknown-tag" "{:a #unknown 1}" "invalid-edn")
   (error-case "reader/builtin-tag" "{:a #inst \"2026-01-01\"}" "invalid-edn")
   (error-case "reader/not-map" "[1 2]" "not-map")
   {:id "files/errors-order"
    :input {:files [{:path "z.edn" :content "nil"} {:path "a.clj" :content "{}"}]
            :rules [(rule ["missing"] "any")]}
    :expected {:issues [] :errors [{:file "a.clj" :code "unsupported-file"}
                                   {:file "z.edn" :code "not-map"}]}}])

(def type-cases
  (into
   [(case-value "types/witness" "{:enabled \"yes\"}" [(rule ["enabled"] "boolean")]
                {:issues [(issue ["enabled"] "type-mismatch")]})
    (case-value "types/all-valid"
                "{:s \"x\" :i 2 :n 2.5 :b false :m {} :v [] :l () :t #{} :k :a :y foo :z nil}"
                (mapv (fn [[k t]] (rule [k] t))
                      [["s" "string"] ["i" "integer"] ["n" "number"] ["b" "boolean"]
                       ["m" "map"] ["v" "vector"] ["l" "list"] ["t" "set"]
                       ["k" "keyword"] ["y" "symbol"] ["z" "nil"]]) {:issues []})
    (case-value "types/missing-and-order" "{:a nil :b 1}"
                [(rule ["z"] "map") (rule ["b"] "number") (rule ["a"] "string") (rule ["a"] "string")]
                {:issues [(issue ["a"] "type-mismatch") (issue ["z"] "missing-key")]})]
   (mapv (fn [[kind value]]
           (case-value (str "types/reject-" kind) (str "{:x " value "}") [(rule ["x"] kind)]
                       {:issues [(issue ["x"] "type-mismatch")]}))
         [["integer" "1.5"] ["number" "\"1\""] ["boolean" "nil"] ["map" "[]"]
          ["vector" "()"] ["list" "[]"] ["set" "[]"] ["keyword" "foo"] ["symbol" ":foo"] ["nil" "false"]])))

(defn cases [capabilities]
  (cond-> base-cases (contains? (set capabilities) "value-types") (into type-cases)))

(defn benefit-witness [suite _ added-capabilities]
  (when (contains? added-capabilities "value-types")
    (let [witness (first (filter #(= "types/witness" (:id %)) suite))]
      (assoc witness :baseline-input (assoc-in (:input witness) [:rules 0 :type] "any")))))

(def descriptor
  {:id contract-id :tool-name "check_edn_config" :capabilities ["required-keys" "value-types"]
   :required-capabilities ["required-keys"] :suffixes [".edn"] :keyword-values []
   :authoring authoring :suite-id contract-id
   :handlers {:schemas :task.edn/schemas :cases :task.edn/cases
              :equivalent :task.edn/equivalent :witness :task.edn/witness}})

(def plugin
  {:plugin/id :seed.task/edn-config :program {:components {} :wiring {} :entries #{}} :adapters {}
   :handlers {:task.edn/schemas schemas :task.edn/cases cases
              :task.edn/equivalent assessment/equivalent-output? :task.edn/witness benefit-witness}
   :contributions {:contract {:target :harness/task-contracts
                              :value {:key (:tool-name descriptor) :value descriptor}}}})
