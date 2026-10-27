(ns ca.jhuo.harness.coding-loop-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.p4-demo :as demo]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.test :refer [deftest is]]))

(deftest coding-loop-uses-real-clojure-test-failures-and-fixes
  (let [directory (temp-dir) result (demo/run! directory)]
    (is (= :completed (:status result)))
    (is (= [1 0] (:test-exits result)))
    (is (= "(ns demo.calc)\n(defn twice [x] (* x 2))\n" (:source result)))
    (is (= 7 (:tool-calls result)))
    (spit (str (.resolve directory "workspace/AGENTS.md")) "Updated project instructions.\n")
    (let [mounts (demo/clojure-mounts)
          host (app/open! {:directory (str (.resolve directory "store"))
                           :workspace (str (.resolve directory "workspace"))
                           :coding {:read-only-mounts mounts}
                           :model-plugin (demo/model (demo/test-command mounts))
                           :model-build-id "p4-scripted-coding-v1"})]
      (try
        (let [state (app/session-state host "coding-demo")
              events (store/events (:store host) "coding-demo")
              result (app/resume! host "coding-demo")]
          (is (= state (agent/replay nil events)))
          (is (= :completed (:status result)))
          (is (= events (store/events (:store host) "coding-demo")))
          (is (= (set ["read" "glob" "grep" "write" "edit" "exec" "exec_output"])
                 (set (get-in (manager/inspect host (manager/capture! host) "workspace") [:coding :tools]))))
          (is (= (files/sha256 "Use ordinary Clojure functions. Run verify.clj after changes.\n")
                 (get-in host [:config :coding :initial-instructions 0 :version])))
          (is (= "Updated project instructions.\n"
                 (get-in (workspace/read! (get-in host [:coding :workspace]) {:path "src/calc.clj"} {})
                         [:instructions 0 :content]))))
        (finally (app/close! host))))))
