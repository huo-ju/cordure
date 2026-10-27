(ns ca.jhuo.harness.p2-demo
  "Offline P2.0-P2.4 demonstration. Candidates are prepared test fixtures,
  not evidence of real-model generation."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]))

(def fixture-files
  {"src/demo/domain/a.clj" "(ns demo.domain.a (:require [demo.infra.db :as db]))"
   "src/demo/domain/b.clj" "(ns demo.domain.b (:require [demo.helper :as h]))"
   "src/demo/helper.clj" "(ns demo.helper (:require [demo.infra.db :as db]))"
   "src/demo/infra/db.clj" "(ns demo.infra.db)"})

(def paths (vec (sort (keys fixture-files))))

(defn prepare-workspace! [root]
  (let [root (files/mkdirs! root)]
    (doseq [[relative content] fixture-files]
      (let [p (.resolve root relative)]
        (files/mkdirs! (.getParent p))
        (when-not (Files/exists p (make-array LinkOption 0)) (files/write-new! p content))))
    (str root)))

(defn model-plugin
  ([] (model-plugin {}))
  ([{:keys [reject-first? batch-after-install?] :or {batch-after-install? true}}]
   {:plugin/id :demo/scripted :program seed/empty-program :handlers {}
    :contributions {:model {:target :harness/models
                            :value {:key :scripted :value {:adapter :demo/scripted :managed? true}}}}
    :adapters
    {:demo/scripted
     (fn [{:keys [command context]}]
       (let [messages (:messages command)
             goal (last (filter #(and (= :user (:role %)) (str/starts-with? (:content %) "Task ")) messages))
             reach (if (str/includes? (:content goal) "direct") "direct" "transitive")
             capabilities (if (= reach "direct") ["direct"] ["direct" "transitive"])
             available (get-in command [:tools "check_namespace_dependencies" :input-schema
                                        :properties :rule :properties :reachability :enum])
             results (filter #(= :tool (:role %)) messages)
             last-result (last results)
             saved (last (filter #(get-in % [:content :manifest]) results))
             validated (last (filter #(get-in % [:content :decision]) results))
             package-id (get-in saved [:content :package-id])
             call (fn [tool arguments suffix]
                    {:tool tool :call/id (str (:request/id command) "/" suffix) :arguments arguments})
             respond (fn [tool args] {:type :tool-calls :calls [(call tool args "call")]})
             revision (get-in context [:bundle :revision])
             manifest {:format 1 :plugin-id "checker/dependencies" :kind "pure-checker"
                       :tool-name "check_namespace_dependencies" :description "Check namespace dependency rules."
                       :entry "plugin/check" :capabilities capabilities}
             save (fn [bad?]
                    (respond "plugin_manager"
                             {:action "save_package" :manifest manifest
                              :source (if bad? "(ns plugin) (defn check ["
                                          (slurp (io/resource (if (= reach "direct")
                                                                "checker-direct.clj" "checker-transitive.clj"))))}))]
         (cond
           (= "check_namespace_dependencies" (:tool last-result))
           (if (get-in last-result [:content :error])
             (throw (ex-info "Demonstration checker failed" {:error/type :demo/checker-failed}))
             {:type :final :content (pr-str (:content last-result))})

           (some #{reach} available)
           (respond "check_namespace_dependencies"
                    {:paths paths :rule {:from-prefix "demo.domain." :to-prefix "demo.infra." :reachability reach}})

           (str/starts-with? (:content goal) "Task C")
           (throw (ex-info "Restart reuse must not regenerate the checker" {:error/type :demo/reuse-missing}))

           (empty? results) (respond "runtime_inspect" {:section "authoring"})
           (= "runtime_inspect" (:tool last-result)) (save (boolean reject-first?))
           (get-in last-result [:content :manifest])
           (respond "plugin_manager" {:action "validate_package" :package-id package-id :expected-revision revision})
           (= :reject (get-in last-result [:content :decision])) (save false)
           (= :accept (get-in validated [:content :decision]))
           {:type :tool-calls
            :calls (cond-> [(call "plugin_manager" {:action "install_package" :package-id package-id
                                                    :evaluation-id (get-in validated [:content :id])
                                                    :expected-revision revision} "install")]
                     batch-after-install? (conj (call "workspace_read" {:paths paths} "must-skip")))}
           :else (throw (ex-info "Unexpected demonstration transcript" {:error/type :demo/transcript})))))} }))

(defn open-demo! [directory & [extra]]
  (let [workspace (prepare-workspace! (.resolve (files/path directory) "workspace"))]
    (app/open! (merge {:directory directory :workspace workspace :allowed-paths paths
                       :provider {:kind "scripted"} :model-build-id "scripted-p2-v1"
                       :model-plugin (model-plugin {:reject-first? true})} extra))))

(defn -main [& [directory mode session-id]]
  (when-not directory
    (throw (ex-info "Usage: p2-demo STORE [build|reuse|resume SESSION]" {:error/type :cli/arguments})))
  (let [host (open-demo! directory)]
    (try
      (cond
        (= "resume" mode)
        (let [result (app/resume! host session-id)]
          (prn {:mode :resume :status (:status result) :reply (:reply result)
                :revision (:revision (store/active-installation (:store host)))}))
        (= "reuse" mode)
        (let [before (count (store/records (:store host) :packages))
              result (app/run-task! host (str "reuse-" (java.util.UUID/randomUUID)) "Task C transitive reuse")]
          (prn {:mode :reuse :status (:status result) :reply (:reply result)
                :packages-before before :packages-after (count (store/records (:store host) :packages))
                :revision (:revision (store/active-installation (:store host)))}))
        :else
        (let [a (app/run-task! host "task-a" "Task A direct dependency check")
              b (app/run-task! host "task-b" "Task B transitive dependency check"
                               {:required-capabilities ["direct" "transitive"]})]
          (prn {:mode :scripted-build :task-a (select-keys a [:status :reply :turns])
                :task-b (select-keys b [:status :reply :turns])
                :packages (count (store/records (:store host) :packages))
                :revision (:revision (store/active-installation (:store host)))})))
      (finally (app/close! host)))))
