(ns ca.jhuo.harness.effect-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.effect-fixture :as fixture]
            [ca.jhuo.harness.effect-tool-test :as data]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.pure-tool-test :as pure]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data manifest]]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]))

(defn- candidate! [host session manifest source]
  (let [result (fixture/candidate! host session manifest source)]
    (is (= :completed (get-in result [:save :status])) (pr-str (get-in result [:save :result])))
    (is (string? (:package-id result)))
    result))

(defn- install! [host session candidate]
  (is (= :accept (get-in candidate [:check :decision])) (pr-str (:check candidate)))
  (let [result (fixture/install! host session candidate)]
    (is (= :completed (:status result)) (pr-str (:result result)))
    result))

(defn- child [directory mode stage interruption]
  (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                        "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                        "clojure.main" "-m" "ca.jhuo.harness.effect-fixture"
                        (str directory) mode (or stage "none") (or interruption "none")]
                 :timeout-ms 120000 :output-bytes 1048576}))

(deftest installed-workflow-composes-real-tools-with-durable-steps-and-no-validation-effects
  (let [directory (temp-dir) host (fixture/open! directory)
        root (get-in host [:config :workspace])]
    (try
      (files/write-new! (str root "/target") "before")
      (files/write-new! (str root "/example.txt") "untouched")
      (let [candidate (candidate! host "append" data/append-manifest data/append-source)]
        (is (= "protocol-and-author-traces" (get-in candidate [:check :validation-level])))
        (is (false? (get-in candidate [:check :independent-task-validation])))
        (is (= 3 (get-in candidate [:check :passed]) (get-in candidate [:check :total])))
        (is (= "untouched" (slurp (str root "/example.txt"))))
        (is (empty? (filter #(= :effect/requested (:event/type %)) (store/events (:store host) "append-validate"))))
        (install! host "install" candidate)
        (let [authoring (manager/inspect host (manager/capture! host) "authoring" "append_text")]
          (is (= "effect-tool" (get-in authoring [:contract :kind])))
          (is (= "plugin/step" (get-in authoring [:contract :entry]))))
        (let [result (fixture/invoke! host "flow" "append_text" {:path "target" :suffix " after"})
              facts (store/events (:store host) "flow")
              requests (filter #(= :effect/requested (:event/type %)) facts)
              settled (filter #(= :effect/result (:event/type %)) facts)]
          (is (= :completed (:status result)))
          (is (= {:content "before after" :status "applied"} (files/decode (:reply result))))
          (is (= "before after" (slurp (str root "/target"))))
          (is (= ["read" "write"] (mapv #(get-in % [:command :tool]) requests)))
          (is (= 3 (count (filter #(= :effect/decision (:event/type %)) facts))))
          (is (= 2 (count settled)))
          (is (every? #(= :settled (:status (store/command (:store host) (get-in % [:command :command/id])))) requests))
          (is (= (:state result) (agent/replay nil facts)))
          (is (= 1 (count (filter #(= :tool (:role %)) (get-in result [:state :messages])))))
          (is (= ["append_text"] (mapv :tool (filter #(= :tool (:role %)) (get-in result [:state :messages])))))))
      (finally (app/close! host)))
    (let [reused (child directory "reuse" nil nil)]
      (is (= [:exited 0] ((juxt :status :exit) reused)) (:stderr reused))
      (is (= :completed (:status (files/decode (:stdout reused)))))
      (is (= "before after again" (slurp (str root "/target"))))
      (with-open [s (store/open! (.resolve directory "store"))]
        (is (= 1 (count (store/records s :packages))))))))

(deftest effect-grants-and-author-trace-failures-block-activation
  (let [host (fixture/open! (temp-dir) {:effects {:allow-tools ["read" "write"]}})]
    (try
      (doseq [[label manifest source code]
              [["denied" (assoc data/append-manifest :effects ["read" "write" "exec"]) data/append-source :effect/denied]
               ["entry" data/append-manifest "(ns plugin) (defn invoke [_] {})" :worker/candidate-exception]
               ["undeclared" data/append-manifest "(ns plugin) (defn step [_] {:type \"call\" :tool \"exec\" :arguments {:argv [\"/bin/true\"]}})" :effect/decision]
               ["wrong-call" data/append-manifest "(ns plugin) (defn step [_] {:type \"call\" :tool \"read\" :arguments {:path \"wrong\"}})" :evaluation/effect-trace]
               ["wrong-schema" (assoc-in data/append-manifest [:examples 0 :effects 0 :arguments] {:file "example.txt"})
                "(ns plugin) (defn step [_] {:type \"call\" :tool \"read\" :arguments {:file \"example.txt\"}})" :schema/invalid]
               ["mock-schema" (assoc-in data/append-manifest [:examples 0 :effects 0 :result] {:version "only"}) data/append-source :schema/invalid]
               ["early-done" data/append-manifest "(ns plugin) (defn step [_] {:type \"done\" :output {:content \"before after\" :status \"applied\"}})" :evaluation/effect-trace]]]
        (testing label
          (let [candidate (candidate! host label manifest source)
                result (fixture/install! host (str label "-install") candidate)]
            (is (= :reject (get-in candidate [:check :decision])))
            (is (= code (get-in candidate [:check :failures 0 :error/type])) (pr-str (:check candidate)))
            (is (= :activation/evaluation-mismatch (get-in result [:result :error :code])))
            (is (= 0 (:revision (manager/capture! host)))))))
      (finally (app/close! host)))))

(deftest internal-read-cannot-authorize-unseen-project-instructions-and-cancellation-stops-new-steps
  (let [directory (temp-dir) root (files/mkdirs! (.resolve directory "workspace/sub"))
        _ (files/write-new! (.resolve root "AGENTS.md") "Keep existing content and report changes.")
        _ (files/write-new! (.resolve root "target") "before")
        host (fixture/open! directory)]
    (try
      (install! host "install" (candidate! host "append" data/append-manifest data/append-source))
      (let [blocked (fixture/invoke! host "instructions" "append_text" {:path "sub/target" :suffix " after"})
            result (files/decode (:reply blocked))]
        (is (= :workspace/instructions-required (get-in result [:error :code])))
        (is (= "sub/AGENTS.md" (get-in result [:error :details :instructions 0 :path])))
        (is (= "before" (slurp (str (.resolve root "target"))))))
      (files/write-new! (.resolve directory "workspace/target") "before")
      (let [cancelled (atom false)
            result (fixture/invoke! host "cancel" "append_text" {:path "target" :suffix " after"}
                                    {:cancelled? #(deref cancelled)
                                     :context {:effect-hook (fn [stage data]
                                                              (when (and (= :effect-after-execute stage) (= 0 (:step data)))
                                                                (reset! cancelled true)))}})
            facts (store/events (:store host) "cancel")]
        (is (= :incomplete (:status result)))
        (is (= "before" (slurp (str (.resolve directory "workspace/target")))))
        (is (= ["read"] (mapv #(get-in % [:command :tool]) (filter #(= :effect/requested (:event/type %)) facts))))
        (is (empty? (store/query (:store host) "SELECT id FROM commands WHERE status!='settled'" []))))
      (finally (app/close! host)))))

(deftest effect-tool-upgrade-and-local-rollback-preserve-unrelated-packages-and-contract-kind
  (let [directory (temp-dir) host (fixture/open! directory)]
    (try
      (files/write-new! (.resolve directory "workspace/config.edn") "{:enabled true}")
      (files/write-new! (.resolve directory "workspace/target") "before")
      (let [v1 (candidate! host "v1" data/append-manifest data/append-source)]
        (install! host "install-v1" v1)
        (let [pure (candidate! host "pure" pure/tool-manifest pure/tool-source)
              checker (candidate! host "checker" (assoc manifest :plugin-id "checker/config" :tool-name "check_edn_config"
                                                        :capabilities ["required-keys"])
                                  (slurp (io/resource "edn-required.source")))]
          (install! host "install-pure" pure)
          ;; Validate the checker again against the new active revision.
          (let [check (:result (app/operate! host "revalidate-checker"
                                             {:action "validate_package" :package-id (:package-id checker) :expected-revision 2}))]
            (install! host "install-checker" (assoc checker :check check)))
          (let [v2 (candidate! host "v2" (assoc data/append-manifest :description "Append with the same durable contract.") data/append-source)
                pinned (manager/capture! host)]
            (install! host "install-v2" v2)
            (is (= (:package-id v1) (get-in pinned [:runtime :root :harness/tools "append_text" :package-id])))
            (is (= :completed (:status (app/operate! host "rollback"
                                                     {:action "rollback" :plugin-id "workflow/append"
                                                      :target-revision 1 :expected-revision 4}))))
            (is (= {"workflow/append" (:package-id v1) "tool/sum" (:package-id pure) "checker/config" (:package-id checker)}
                   (into {} (map (juxt :plugin-id :package-id)) (:packages (store/active-installation (:store host))))))
            (is (= "before after" (:content (files/decode (:reply (fixture/invoke! host "use" "append_text"
                                                                                   {:path "target" :suffix " after"}))))))
            (let [changed (packages/save! (:store host) (get-in host [:worker :id]) "kind-change"
                                          (assoc pure/tool-manifest :plugin-id "workflow/append" :tool-name "append_text") pure/tool-source)]
              (is (= :package/task-change
                     (:error/type (error-data #(manager/candidate host (store/active-installation (:store host)) (:package-id changed))))))))))
      (finally (app/close! host)))))
