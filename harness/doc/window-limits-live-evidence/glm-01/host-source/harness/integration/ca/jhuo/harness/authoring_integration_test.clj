(ns ca.jhuo.harness.authoring-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.effect-fixture :as fixture]
            [ca.jhuo.harness.effect-tool-test :as data]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files LinkOption]))

(deftest scoped-inspection-provides-an-executable-example-without-the-whole-catalog
  (let [directory (temp-dir) host (fixture/open! directory)]
    (try
      (let [bundle (manager/capture! host)
            catalog (manager/inspect host bundle "runtime")
            full (manager/inspect host bundle "runtime" nil {:detail "full"})
            index (manager/inspect host bundle "authoring")
            selected (manager/inspect host bundle "authoring" "new_file_tool"
                                      {:kind "effect-tool" :tool-names ["read" "write"]})
            guide (:contract selected)
            descriptor (get-in (manager/inspect host bundle "runtime" "read") [:tools "read"])]
        (is (= (set (keys (:tools full))) (set (keys (:tools catalog)))))
        (is (every? #(not (contains? % :input-schema)) (vals (:tools catalog))))
        (is (< (count (files/encode catalog)) (/ (count (files/encode full)) 2)))
        (is (= ["pure-checker" "pure-tool" "effect-tool"] (:kinds index)))
        (is (not (contains? index :manifest-schema)))
        (is (not (contains? index :contract)))
        (is (= "effect-tool" (:kind guide)))
        (is (= "plugin/step" (:entry guide)))
        (is (= #{"read" "write"} (set (keys (:tools selected)))))
        (is (= (:output-schema (get coding/tool-contracts "read")) (:output-schema descriptor)))
        (is (not (contains? descriptor :adapter)))
        (is (not (contains? (:grants guide) :tools)))
        (is (= "pure-tool" (get-in (manager/inspect host bundle "authoring" "new_tool") [:contract :kind])))
        (is (= "pure-checker" (get-in (manager/inspect host bundle "authoring" "check_edn_config") [:contract :kind])))
        (is (= :inspect/kind (:error/type (error-data #(manager/inspect host bundle "authoring" "check_edn_config" {:kind "effect-tool"})))))
        (is (= :inspect/tool (:error/type (error-data #(manager/inspect host bundle "runtime" "missing_tool")))))
        (let [response (fixture/invoke! host "inspect-through-tool" "runtime_inspect"
                                        {:section "authoring" :kind "effect-tool" :tool-names ["read"]})
              result (files/decode (:reply response))]
          (is (= "effect-tool" (get-in result [:contract :kind])))
          (is (= #{"read"} (set (keys (:tools result))))))
        (let [candidate (fixture/candidate! host "documented-example" (:example-manifest guide) (:source-template guide))]
          (is (= :accept (get-in candidate [:check :decision])) (pr-str candidate))
          (is (not (Files/exists (.resolve directory "workspace/example.txt") (make-array LinkOption 0))))
          (is (= :completed (:status (fixture/install! host "install-example" candidate))))
          (files/write-new! (.resolve directory "workspace/actual.txt") "one\ntwo\n")
          (let [result (fixture/invoke! host "example-use" "example_line_count" {:path "actual.txt"})]
            (is (= :completed (:status result)))
            (is (= {:total_lines 2} (files/decode (:reply result)))))))
      (finally (app/close! host)))))

(deftest source-check-loads-in-isolation-without-calling-an-entry-or-admitting-a-package
  (let [directory (temp-dir) host (fixture/open! directory)
        protected (.resolve directory "workspace/protected.txt")]
    (try
      (files/write-new! protected "unchanged")
      (doseq [name ["check" "invoke" "step"]]
        (let [source (str "(ns plugin) (defn " name " [_] (throw (ex-info \"must not invoke\" {})))")
              result (app/operate! host (str "check-" name)
                                   {:action "check_source" :entry (str "plugin/" name) :source source})
              state (app/session-state host (str "check-" name))
              facts (store/events (:store host) (str "check-" name))]
          (is (= :completed (:status result)) (pr-str result))
          (is (= "checked" (get-in result [:result :status])))
          (is (= (files/sha256 source) (get-in result [:result :source-sha256])))
          (is (false? (get-in result [:result :installation-eligible])))
          (is (= "isolated-load-only" (get-in result [:result :validation-level])))
          (is (zero? (:candidate-count state)))
          (is (= state (agent/replay nil facts)))
          (is (= source (get-in (first (filter #(= :tool/requested (:event/type %)) facts)) [:command :arguments :source])))))
      (doseq [[id source]
              [["syntax" "(ns plugin) (defn step ["]
               ["missing-entry" "(ns plugin) (defn invoke [_] nil)"]
               ["load-effect" (str "(ns plugin) (spit " (pr-str (str protected)) " \"changed\") (defn step [_] nil)")]]]
        (let [result (app/operate! host id {:action "check_source" :entry "plugin/step" :source source})]
          (is (= :worker/candidate-exception (get-in result [:result :error :code])) (pr-str result))
          (is (= "load" (get-in result [:result :error :details :diagnostic :phase])))
          (is (seq (get-in result [:result :error :details :diagnostic :causes])))))
      (is (= "unchanged" (slurp (str protected))))
      (is (empty? (store/records (:store host) :packages)))
      (is (empty? (store/records (:store host) :evaluations)))
      (is (zero? (:revision (manager/capture! host))))
      (is (empty? (store/query (:store host) "SELECT id FROM commands WHERE status!='settled'" [])))
      (with-open [paths (Files/list (.resolve (:root (:store host)) "source-checks"))]
        (is (empty? (.toList paths))))
      (finally (app/close! host)))))

(deftest author-trace-rejections-report-bounded-step-and-schema-diagnostics
  (let [host (fixture/open! (temp-dir))]
    (try
      (doseq [[id manifest source code path]
              [["call" data/append-manifest
                "(ns plugin) (defn step [_] {:type \"call\" :tool \"read\" :arguments {:path (apply str (repeat 5000 \"x\"))}})"
                :evaluation/effect-trace ["effects" 0]]
               ["arguments" (assoc-in data/append-manifest [:examples 0 :effects 0 :arguments] {:file "example.txt"})
                "(ns plugin) (defn step [_] {:type \"call\" :tool \"read\" :arguments {:file \"example.txt\"}})"
                :schema/invalid ["effects" 0 "arguments" "path"]]
               ["result" (assoc-in data/append-manifest [:examples 0 :effects 0 :result] {:version "only"})
                data/append-source :schema/invalid ["effects" 0 "result" "path"]]
               ["output" (assoc-in data/append-manifest [:examples 0 :output :content] "wrong")
                data/append-source :evaluation/unexpected-result ["output"]]]]
        (testing id
          (let [candidate (fixture/candidate! host id manifest source)
                failure (get-in candidate [:check :failures 0])
                problems (:problems failure)]
            (is (= :reject (get-in candidate [:check :decision])) (pr-str candidate))
            (is (= code (:error/type failure)))
            (is (some #(= path (:path %)) problems) (pr-str failure))
            (is (<= 1 (count problems) 20))
            (when (= id "call")
              (is (str/includes? (:expected-preview (first problems)) "example.txt"))
              (is (= 1024 (count (:actual-preview (first problems)))))))))
      (is (zero? (:revision (manager/capture! host))))
      (finally (app/close! host)))))

(deftest exec-author-traces-reject-impossible-statuses-before-any-effect
  (let [directory (temp-dir) host (fixture/open! directory)
        marker (.resolve directory "workspace/exec-status-marker")
        arguments {:argv ["/usr/bin/touch" "exec-status-marker"]}
        source (str "(ns plugin)\n"
                    "(defn step [{:keys [results]}]\n"
                    "  (if (empty? results)\n"
                    "    {:type \"call\" :tool \"exec\" :arguments " (pr-str arguments) "}\n"
                    "    {:type \"done\" :output (select-keys (:result (last results)) [:status :exit_code])}))\n")
        manifest {:format 1 :plugin-id "test/exec-status" :kind "effect-tool"
                  :tool-name "exec_status_probe" :description "Probe the published process status contract."
                  :entry "plugin/step" :effects ["exec"]
                  :input-schema {:type "object" :properties {} :additionalProperties false}
                  :output-schema {:type "object" :properties {:status {:type "string"} :exit_code {:type "integer"}}
                                  :required ["status" "exit_code"] :additionalProperties false}
                  :examples [{:input {} :effects [{:tool "exec" :arguments arguments
                                                  :result {:execution_id "example-command" :status "completed"
                                                           :exit_code 0 :output_complete true :recovered false}}]
                              :output {:status "completed" :exit_code 0}}]}]
    (try
      (let [rejected (fixture/candidate! host "invalid-status" manifest source)
            failure (get-in rejected [:check :failures 0])]
        (is (= :reject (get-in rejected [:check :decision])))
        (is (= :schema/invalid (:error/type failure)))
        (is (some #(and (= :enum (:code %)) (= ["effects" 0 "result" "status"] (:path %))) (:problems failure)))
        (is (Files/notExists marker (make-array LinkOption 0)))
        (is (zero? (:revision (manager/capture! host)))))
      (let [valid (-> manifest
                      (assoc-in [:examples 0 :effects 0 :result :status] "exited")
                      (assoc-in [:examples 0 :output :status] "exited"))
            accepted (fixture/candidate! host "valid-status" valid source)]
        (is (= :accept (get-in accepted [:check :decision])) (pr-str accepted))
        (is (Files/notExists marker (make-array LinkOption 0)))
        (is (= :completed (:status (fixture/install! host "install-status" accepted))))
        (let [result (fixture/invoke! host "actual-status" "exec_status_probe" {})]
          (is (= :completed (:status result)))
          (is (= {:status "exited" :exit_code 0} (files/decode (:reply result))))
          (is (Files/isRegularFile marker (make-array LinkOption 0)))))
      (finally (app/close! host)))))

(deftest author-traces-use-the-configured-read-window-before-any-effect
  (let [directory (temp-dir)
        host (fixture/open! directory {:coding {:limits {:read-lines 1 :max-read-lines 2}}})
        reads (atom 0) read! workspace/read!
        source (str "(ns plugin)\n"
                    "(defn step [{:keys [input results]}]\n"
                    "  (if (empty? results)\n"
                    "    {:type \"call\" :tool \"read\" :arguments {:path \"window.txt\" :limit (:limit input)}}\n"
                    "    {:type \"done\" :output {:count (count (:lines (:result (last results))))}}))\n")
        manifest {:format 1 :plugin-id "test/read-window" :kind "effect-tool"
                  :tool-name "read_window_probe" :description "Read within the configured window."
                  :entry "plugin/step" :effects ["read"]
                  :input-schema {:type "object" :properties {:limit {:type "integer" :minimum 1}}
                                 :required ["limit"] :additionalProperties false}
                  :output-schema {:type "object" :properties {:count {:type "integer"}}
                                  :required ["count"] :additionalProperties false}
                  :examples [{:input {:limit 3}
                              :effects [{:tool "read" :arguments {:path "window.txt" :limit 3}
                                         :result {:path "window.txt" :version "example" :instructions []
                                                  :lines [{:number 1 :text "one"} {:number 2 :text "two"}]
                                                  :total-lines 3 :truncated true :next-offset 3}}]
                              :output {:count 2}}]}]
    (try
      (files/write-new! (.resolve directory "workspace/window.txt") "one\ntwo\nthree\n")
      (with-redefs [workspace/read! (fn [& arguments] (swap! reads inc) (apply read! arguments))]
        (let [rejected (fixture/candidate! host "invalid-window" manifest source)
              failure (get-in rejected [:check :failures 0])]
          (is (= :reject (get-in rejected [:check :decision])))
          (is (= :schema/invalid (:error/type failure)))
          (is (some #(and (= :maximum (:code %)) (= ["effects" 0 "arguments" "limit"] (:path %)))
                    (:problems failure)))
          (is (zero? @reads))
          (is (zero? (:revision (manager/capture! host)))))
        (let [valid (-> manifest
                        (assoc-in [:examples 0 :input :limit] 2)
                        (assoc-in [:examples 0 :effects 0 :arguments :limit] 2))
              accepted (fixture/candidate! host "valid-window" valid source)]
          (is (= :accept (get-in accepted [:check :decision])) (pr-str accepted))
          (is (zero? @reads))
          (is (= :completed (:status (fixture/install! host "install-window" accepted))))
          (let [result (fixture/invoke! host "actual-window" "read_window_probe" {:limit 2})]
            (is (= :completed (:status result)))
            (is (= {:count 2} (files/decode (:reply result))))
            (is (= 1 @reads)))))
      (finally (app/close! host)))))
