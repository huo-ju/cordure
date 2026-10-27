(ns ca.jhuo.harness.assessment
  "Fixed test inputs and an independent graph oracle; candidate code never sees
  expected answers. Assessment is a pure function over host observations."
  (:require [ca.jhuo.harness.schema :as schema]
            [clojure.string :as str]))

(defn equivalent-output? [expected actual]
  (let [canonical (fn [value]
                    (let [value (schema/json-value value)]
                      (if (empty? (get value "errors")) (dissoc value "errors") value)))]
    (= (canonical expected) (canonical actual))))

(defn- path-to [graph from to]
  ;; Exhaustive simple paths on the small oracle graphs, independent of the
  ;; breadth-first implementation in the prepared demonstration candidate.
  (letfn [(paths [path]
            (if (= to (last path))
              [path]
              (mapcat #(paths (conj path %))
                      (remove (set path) (get graph (last path))))))]
    (first (sort-by (juxt count identity) (paths [from])))))

(defn graph-output [graph paths reachability]
  {:violations
   (vec (for [from (sort (keys graph)) :when (str/starts-with? from "demo.domain.")
              to (sort (set (concat (keys graph) (mapcat val graph))))
              :when (str/starts-with? to "demo.infra.")
              :let [path (if (= "direct" reachability)
                           (when (some #{to} (get graph from)) [from to])
                           (path-to graph from to))]
              :when path]
          {:file (get paths from) :namespace from :dependency to :via path}))})

(defn graph-case [id graph reachability]
  (let [paths (into {} (map (fn [n] [n (str "src/" (str/replace n "." "/") ".clj")]) (keys graph)))]
    {:id id :input {:files (mapv (fn [[n deps]]
                                  {:path (get paths n)
                                   :content (str "(ns " n
                                                 (when (seq deps)
                                                   (str " (:require " (str/join " " (sort deps)) ")")) ")")})
                                (sort-by key graph))
                   :rule {:from-prefix "demo.domain." :to-prefix "demo.infra." :reachability reachability}}
     :expected (graph-output graph paths reachability)}))

(defn- source-case [id files expected]
  {:id id :input {:files files :rule {:from-prefix "demo.domain." :to-prefix "demo.infra."
                                     :reachability "direct"}} :expected expected})

(def ^:private parsing-cases
  [(source-case "alias-and-comments"
                [{:path "a.clj" :content "; (ns fake (:require demo.infra.fake))\n(ns demo.domain.a (:require [demo.infra.db :as db]))\n(def note \"(:require demo.infra.fake)\")"}]
                {:violations [{:file "a.clj" :namespace "demo.domain.a" :dependency "demo.infra.db"
                               :via ["demo.domain.a" "demo.infra.db"]}]})
   (source-case "no-ns" [{:path "a.clj" :content "(def x 1)"}]
                {:violations [] :errors [{:code "missing-namespace" :file "a.clj"}]})
   (source-case "ns-docstring" [{:path "a.clj" :content "(ns demo.domain.a \"Description\" (:require demo.infra.db))"}]
                {:violations [{:file "a.clj" :namespace "demo.domain.a" :dependency "demo.infra.db"
                               :via ["demo.domain.a" "demo.infra.db"]}]})
   (source-case "ns-attributes" [{:path "a.clj" :content "(ns demo.domain.a \"Description\" {:author \"example\"} (:require demo.infra.db))"}]
                {:violations [{:file "a.clj" :namespace "demo.domain.a" :dependency "demo.infra.db"
                               :via ["demo.domain.a" "demo.infra.db"]}]})
   (source-case "reader-eval" [{:path "a.clj" :content "#=(System/exit 7) (ns demo.domain.a)"}]
                {:violations [] :errors [{:code "unsupported-source" :file "a.clj"}]})
   (source-case "reader-conditional" [{:path "a.clj" :content "#?(:clj (ns demo.domain.a))"}]
                {:violations [] :errors [{:code "unsupported-source" :file "a.clj"}]})
   (source-case "no-eval-program" [{:path "a.clj" :content "(ns demo.domain.a) (throw (Exception. \"must not execute\"))"}]
                {:violations []})
   (source-case "unsupported-file" [{:path "a.cljs" :content "(ns demo.domain.a)"}]
                {:violations [] :errors [{:code "unsupported-file" :file "a.cljs"}]})
   (source-case "duplicate-ns" [{:path "a.clj" :content "(ns demo.domain.a)"}
                                {:path "b.clj" :content "(ns demo.domain.a)"}]
                {:violations [] :errors [{:code "duplicate-namespace" :file "b.clj"}]})
   (source-case "unsupported-require" [{:path "a.clj" :content "(ns demo.domain.a (:require [demo.infra.db :refer :all]))"}]
                {:violations [] :errors [{:code "unsupported-source" :file "a.clj"}]})])

(defn- random-graph [seed]
  (let [r (java.util.Random. seed)
        nodes ["demo.domain.a" "demo.domain.b" "demo.helper.a" "demo.helper.b"
               "demo.helper.c" "demo.infra.db" "demo.infra.cache"]]
    (into {} (for [from nodes] [from (vec (for [to nodes :when (< (.nextDouble r) 0.24)] to))]))))

(defn cases [capabilities]
  (let [graphs [{:id "direct" :graph {"demo.domain.a" ["demo.infra.db"] "demo.infra.db" []}}
                {:id "transitive" :graph {"demo.domain.a" ["demo.helper.a"]
                                            "demo.helper.a" ["demo.infra.db"] "demo.infra.db" []}}
                {:id "cycle-and-tie" :graph {"demo.domain.a" ["demo.helper.b" "demo.helper.a"]
                                               "demo.helper.a" ["demo.domain.a" "demo.infra.db"]
                                               "demo.helper.b" ["demo.infra.db"] "demo.infra.db" []}}]
        graph-tests (for [reach (sort capabilities)
                          {:keys [id graph]} (concat graphs
                                                     (for [seed [503201 503202 503203]]
                                                       {:id (str "graph-" seed) :graph (random-graph seed)}))]
                      (graph-case (str reach "/" id) graph reach))]
    (into parsing-cases graph-tests)))

(defn assess [expected-ids observations]
  (let [observed-ids (mapv :case-id observations)
        complete? (and (seq expected-ids) (= (set expected-ids) (set observed-ids))
                       (= (count observed-ids) (count (distinct observed-ids))))
        failures (filterv #(not (true? (:passed? %))) observations)]
    {:decision (if (and complete? (empty? failures)) :accept :reject)
     :complete? (boolean complete?) :passed (count (filter :passed? observations))
     :total (count expected-ids)
     :failures (mapv #(select-keys % [:case-id :error/type :diagnostic :problems]) (take 5 failures))}))
