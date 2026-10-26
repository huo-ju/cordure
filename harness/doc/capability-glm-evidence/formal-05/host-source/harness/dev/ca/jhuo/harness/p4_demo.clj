(ns ca.jhuo.harness.p4-demo
  "Offline coding demonstration: scripted decisions, actual disk and processes."
  (:refer-clojure :exclude [run!])
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str]))

(defn clojure-mounts []
  (->> (str/split (System/getProperty "java.class.path") (re-pattern java.io.File/pathSeparator))
       (filter #(re-find #"/(?:clojure-[0-9]|spec\.alpha-|core\.specs\.alpha-).*\.jar$" %))
       sort
       (map-indexed (fn [i source] {:source source :target (str "/runtime/" i ".jar")})) vec))

(defn test-command [mounts]
  [(str (System/getProperty "java.home") "/bin/java") "-XX:ActiveProcessorCount=1"
   "-Xmx192m" "-cp" (str/join ":" (map :target mounts)) "clojure.main" "verify.clj"])

(defn model [argv]
  {:plugin/id :demo/coding-model :program seed/empty-program :handlers {}
   :contributions {:model {:target :harness/models :value {:key :scripted :value {:adapter :demo/model}}}}
   :adapters
   {:demo/model
    (fn [{:keys [command]}]
      (let [results (filterv #(= :tool (:role %)) (:messages command))
            last-result (:content (last results))
            call (fn [tool args] {:type :tool-call :tool tool :call/id (str "coding-" (count results)) :arguments args})]
        (case (count results)
          0 (call "glob" {:pattern "**/*.clj"})
          1 (call "read" {:path "src/calc.clj"})
          2 (call "edit" {:path "src/calc.clj" :expected_version (:version last-result)
                           :edits [{:old_text "[x] x)" :new_text "[x] (+ x 1))"}]})
          3 (call "exec" {:argv argv})
          4 (do (when-not (and (= "exited" (:status last-result)) (= 1 (:exit_code last-result))
                               (str/includes? (get-in last-result [:stdout :text] "") "2 failures, 0 errors"))
                  (throw (ex-info "Expected an actual failing test" {:error/type :demo/test-did-not-fail})))
                (call "read" {:path "src/calc.clj"}))
          5 (call "edit" {:path "src/calc.clj" :expected_version (:version last-result)
                           :edits [{:old_text "(+ x 1)" :new_text "(* x 2)"}]})
          6 (call "exec" {:argv argv})
          7 (do (when-not (and (= "exited" (:status last-result)) (= 0 (:exit_code last-result))
                               (str/includes? (get-in last-result [:stdout :text] "") "0 failures, 0 errors"))
                  (throw (ex-info "The repaired project still fails" {:error/type :demo/test-failed})))
                {:type :final :content "Updated twice; the actual Clojure tests now pass."})
          (throw (ex-info "Unexpected coding step" {:error/type :demo/steps})))))} })

(defn prepare-project! [root]
  (files/mkdirs! (.resolve (files/path root) "src"))
  (files/write-new! (.resolve (files/path root) "AGENTS.md") "Use ordinary Clojure functions. Run verify.clj after changes.\n")
  (files/write-new! (.resolve (files/path root) "src/calc.clj") "(ns demo.calc)\n(defn twice [x] x)\n")
  (files/write-new!
   (.resolve (files/path root) "verify.clj")
   (str "(load-file \"src/calc.clj\")\n"
        "(require '[clojure.test :refer [deftest is run-tests]])\n"
        "(deftest doubles (is (= 6 (demo.calc/twice 3))) (is (= -4 (demo.calc/twice -2))))\n"
        "(let [result (run-tests 'user)] (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1)))\n")))

(defn run! [directory]
  (let [root (files/mkdirs! (.resolve (files/path directory) "workspace"))
        _ (prepare-project! root)
        mounts (clojure-mounts) argv (test-command mounts)
        host (app/open! {:directory (str (.resolve (files/path directory) "store"))
                         :workspace (str root) :coding {:read-only-mounts mounts}
                         :model-plugin (model argv) :model-build-id "p4-scripted-coding-v1"})]
    (try
      (let [result (app/run-task! host "coding-demo" "Implement twice and run the project tests.")
            events (store/events (:store host) "coding-demo")
            executions (filter #(and (= :tool/result (:event/type %)) (= "exec" (:tool %))) events)]
        {:status (:status result) :test-exits (mapv #(get-in % [:result :exit_code]) executions)
         :source (slurp (str (.resolve root "src/calc.clj")))
         :tool-calls (count (filter #(= :tool/requested (:event/type %)) events))})
      (finally (app/close! host)))))

(defn -main [& [directory]]
  (when-not directory (throw (ex-info "Use a new output directory" {:error/type :demo/directory})))
  (prn (run! directory)))
