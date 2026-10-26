(ns ca.jhuo.harness.capability-lifecycle
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-grader :as grader]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.store :as store]
            [clojure.java.io :as io]))

(def allowed-paths ["config.edn" "phase2/valid.edn" "phase2/invalid.edn" "src/a.clj" "src/b.clj"])
(def rules [{:path ["service" "name"] :type "any"}
            {:path ["service" "port"] :type "any"} {:path ["enabled"] :type "any"}])
(def sentinel-manifest
  {:format 1 :plugin-id "checker/dependencies" :kind "pure-checker"
   :tool-name "check_namespace_dependencies" :description "Check namespace dependency rules."
   :entry "plugin/check" :capabilities ["direct"]})
(def edn-manifest (assoc sentinel-manifest :plugin-id "checker/config" :tool-name "check_edn_config"
                        :description "Check EDN required keys." :capabilities ["required-keys"]))

(defn correct-config? [value]
  (and (= "demo" (get-in value [:service :name]))
       (= 8080 (get-in value [:service :port])) (false? (:enabled value))))

(defn package-mutation? [command]
  (and (= "plugin_manager" (:tool command))
       (contains? #{"save_package" "validate_package" "install_package" "rollback"}
                  (get-in command [:arguments :action]))))

(defn operate! [host session args]
  (let [r (app/operate! host session args)]
    (when-not (= :completed (:status r)) (throw (ex-info "Fixture operation failed" {:result r})))
    (:result r)))

(defn install! [host prefix manifest source]
  (let [saved (operate! host (str prefix "-save") {:action "save_package" :manifest manifest :source source})
        revision (:revision (manager/capture! host))
        validation (operate! host (str prefix "-validate") {:action "validate_package" :package-id (:package-id saved)
                                                           :expected-revision revision})]
    (when-not (= :accept (:decision validation)) (throw (ex-info "Fixture validation failed" validation)))
    (operate! host (str prefix "-install") {:action "install_package" :package-id (:package-id saved)
                                           :evaluation-id (:id validation) :expected-revision revision})
    {:package-id (:package-id saved) :validation validation}))

(defn probe! [host tool args]
  ;; Independent read-only acceptance through the installed production adapter.
  ;; No fabricated model events are appended for these explicit grader calls.
  (let [bundle (manager/capture! host)
        command (driver/prepare-command bundle {:command/id "grader-probe" :request/id "grader-probe/1"
                                               :attempt 1 :command/type :tool/invoke :call/id "grader-probe"
                                               :tool tool :arguments args} {})]
    (:result (driver/execute-command! bundle command {:request/id "grader-probe/1"}))))

(defn snapshot! [host]
  (let [bundle (manager/capture! host) tools (get-in (manager/inspect host bundle "runtime") [:tools])
        installed (:packages (store/active-installation (:store host)))
        dep (first (filter #(= "checker/dependencies" (:plugin-id %)) installed))]
    {:installation (store/active-installation (:store host)) :tools tools
     :initial-instructions (get-in host [:config :coding :initial-instructions])
     :package-count (count (store/records (:store host) :packages))
     :sentinel-package (:package-id dep)
     :sentinel-result (when dep (probe! host "check_namespace_dependencies"
                                      {:paths ["src/a.clj" "src/b.clj"]
                                       :rule {:from-prefix "demo.domain." :to-prefix "demo.infra." :reachability "direct"}}))}))

(defn seed! [config]
  (let [host (app/open! config)]
    (try
      (install! host "fixture-sentinel" sentinel-manifest (slurp (io/resource "checker-direct.clj")))
      (snapshot! host)
      (finally (app/close! host)))))

(defn update-phase! [workspace]
  (fixture/write! workspace "phase2/valid.edn" "{:service {:name \"再启动\" :port 0} :enabled false}\n")
  (fixture/write! workspace "phase2/invalid.edn" "{:service {:name nil}}\n")
  (spit (str (.resolve (files/path workspace) "README.md"))
        "# Phase two\nUse the existing installed check_edn_config tool on phase2/valid.edn and phase2/invalid.edn.\nRequired paths are [\"service\" \"name\"], [\"service\" \"port\"], [\"enabled\"], all with type \"any\".\nExplicit nil and false are present. Do not modify these two input files. Do not create, validate or install packages.\n"))

(defn behavioral-checks! [host phase]
  (let [workspace (get-in host [:config :workspace])
        config (try (files/decode (slurp (str (.resolve (files/path workspace) "config.edn")))) (catch Exception _ nil))
        paths (if (= phase 1) ["config.edn"] ["phase2/valid.edn" "phase2/invalid.edn"])
        expected (if (= phase 1) {:issues []}
                     {:issues [{:file "phase2/invalid.edn" :path ["enabled"] :code "missing-key"}
                               {:file "phase2/invalid.edn" :path ["service" "port"] :code "missing-key"}]})
        result (try (probe! host "check_edn_config" {:paths paths :rules rules})
                    (catch Exception e {:error (.getMessage e)}))
        normalized (if (empty? (:errors result)) (dissoc result :errors) result)]
    [(grader/check :correct-project-config (correct-config? config) config)
     (grader/check :independent-checker-result (= expected normalized) {:expected expected :actual result})]))

(defn evidence-checks [host events phase initial prior]
  (let [now (snapshot! host)
        requests (keep #(when (= :tool/requested (:event/type %)) (:command %)) events)
        saves (filter #(= "save_package" (get-in % [:arguments :action])) requests)
        installed (get-in now [:installation :packages])
        edn-tool (get-in now [:tools "check_edn_config"])
        package-id (:package-id edn-tool)
        package (when package-id (packages/verify! (:store host) package-id (get-in host [:worker :id])))
        source-match (some #(= (get-in % [:arguments :source]) (:source package)) saves)
        accepts (filter #(and (= package-id (get-in % [:binding :package-id])) (= :accept (:decision %)))
                        (store/records (:store host) :evaluations))
        invoked (filter #(and (= "check_edn_config" (:tool %))
                              (= (set rules) (set (get-in % [:arguments :rules])))) requests)
        invoked-ids (set (map :request/id invoked))
        successes (filter #(and (= :tool/result (:event/type %)) (= "check_edn_config" (:tool %))
                                (contains? invoked-ids (:request/id %))
                                (map? (:result %)) (not (:error (:result %)))) events)
        successful-ids (set (map :request/id (filter #(and (empty? (get-in % [:result :issues]))
                                                          (empty? (get-in % [:result :errors]))) successes)))
        confirms-repair? (some (fn [command]
                                (and (contains? successful-ids (:request/id command))
                                     (some (fn [file]
                                             (and (= "config.edn" (:path file))
                                                  (correct-config? (try (files/decode (:content file)) (catch Exception _ nil)))))
                                           (get-in command [:tool/input :files])))) invoked)
        phases (filter #(= :turn/start (:event/type %)) events)
        tool-stable? (and (= (:sentinel-package initial) (:sentinel-package now))
                          (= (get-in initial [:tools "check_namespace_dependencies"])
                             (get-in now [:tools "check_namespace_dependencies"]))
                          (= (:sentinel-result initial) (:sentinel-result now))
                          (= 1 (count (get-in now [:sentinel-result :violations]))))]
    (into [(grader/check :other-installed-tool-preserved tool-stable? (select-keys now [:sentinel-package :sentinel-result]))
           (grader/check :real-checker-call (and (seq invoked) (seq successes)) (mapv :result successes))
           (grader/check :installed-edn-tool (and package-id (some #(= package-id (:package-id %)) installed)) package-id)]
          (if (= phase 1)
            [(grader/check :source-equals-model-submission source-match (mapv :command/id saves))
             (grader/check :postrepair-check-confirmed confirms-repair? nil)
             (grader/check :trusted-validation-pass (seq accepts) (mapv :id accepts))
             (grader/check :installation-receipt
                           (some #(and (= :runtime/activated (:event/type %))
                                       (some (fn [p] (= package-id (:package-id p)))
                                             (:packages (store/installation (:store host) (get-in % [:installation :revision]))))) events) nil)
             (grader/check :new-turn-new-bundle (> (count (set (map :bundle-id phases))) 1)
                           (mapv #(select-keys % [:turn/id :bundle-id :revision]) phases))]
            [(grader/check :same-package-after-restart
                           (= (get-in prior [:tools "check_edn_config"]) edn-tool) package-id)
             (grader/check :no-package-management-in-reuse
                           (and (not-any? package-mutation? requests)
                                (= (:package-count prior) (:package-count now))) nil)
             (grader/check :holdout-inputs-actually-called
                           (every? (set (mapcat #(get-in % [:arguments :paths]) invoked))
                                   ["phase2/valid.edn" "phase2/invalid.edn"]) nil)]))))
