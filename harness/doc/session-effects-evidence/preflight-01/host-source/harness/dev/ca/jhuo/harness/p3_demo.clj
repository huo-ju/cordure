(ns ca.jhuo.harness.p3-demo
  "Offline two-tool lifecycle support. Prepared fixtures are not model evidence."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.p2-demo :as p2]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]))

(def paths (conj p2/paths "config.edn"))
(defn prepare-workspace! [root]
  (let [root (files/path (p2/prepare-workspace! root))
        path (.resolve root "config.edn")]
    (when-not (Files/exists path (make-array LinkOption 0))
      (files/write-new! path "{:paths [\"src\"] :enabled \"yes\"}"))
    (str root)))

(defn model-plugin []
  {:plugin/id :demo/p3 :program seed/empty-program :handlers {}
   :contributions {:model {:target :harness/models
                          :value {:key :scripted :value {:adapter :demo/p3 :managed? true}}}}
   :adapters
   {:demo/p3
    (fn [{:keys [command]}]
      (let [messages (:messages command)
            last-message (last messages)
            goal (:content (last (filter #(= :user (:role %)) messages)))
            typed? (str/includes? goal "typed")
            transitive? (str/includes? goal "transitive")
            names (cond (str/includes? goal "both") ["check_namespace_dependencies" "check_edn_config"]
                        (str/includes? goal "EDN") ["check_edn_config"]
                        :else ["check_namespace_dependencies"])]
        (if (= :tool (:role last-message))
          {:type :final :content (pr-str (into {} (map (juxt :tool :content)) (filter #(= :tool (:role %)) messages)))}
          {:type :tool-calls
           :calls (mapv (fn [tool]
                          (when-not (get-in command [:tools tool])
                            (throw (ex-info "Expected installed tool" {:error/type :demo/reuse-missing})))
                          {:tool tool :call/id (str (:request/id command) "/" tool)
                           :arguments
                           (if (= "check_edn_config" tool)
                             {:paths ["config.edn"] :rules [{:path ["enabled"] :type (if typed? "boolean" "any")}]}
                             {:paths p2/paths :rule {:from-prefix "demo.domain." :to-prefix "demo.infra."
                                                     :reachability (if transitive? "transitive" "direct")}})}) names)})))}})

(defn open-demo! [directory]
  (app/open! {:directory directory
              :workspace (prepare-workspace! (.resolve (files/path directory) "workspace"))
              :allowed-paths paths :provider {:kind "scripted"}
              :model-build-id "scripted-p3-v1" :model-plugin (model-plugin)}))

(defn -main [& [directory mode]]
  (when-not (= "reuse" mode) (throw (ex-info "Usage: p3-demo STORE reuse" {})))
  (let [host (open-demo! directory)]
    (try
      (let [before (count (store/records (:store host) :packages))
            result (app/run-task! host "fresh-jvm-both" "Check both transitive required")]
        (prn {:status (:status result) :values (files/decode (:reply result))
              :revision (:revision (store/active-installation (:store host)))
              :packages-before before :packages-after (count (store/records (:store host) :packages))
              :model-requests (get-in result [:state :model-requests])}))
      (finally (app/close! host)))))
