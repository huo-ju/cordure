(ns ca.jhuo.harness.uninstall-fixture
  "Abrupt JVM exit after removal commits; reuse the same source and store."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.pure-tool-fixture :as fixture]
            [ca.jhuo.harness.store :as store]))

(defn -main [& [directory mode]]
  (let [host (fixture/open! directory
                            {:fault (fn [stage]
                                      (when (and (= "crash" mode) (= :after-commit stage))
                                        (.halt (Runtime/getRuntime) 67)))})]
    (try
      (case mode
        "crash" (app/operate! host "remove-crash" {:action "uninstall" :plugin-id "tool/sum" :expected-revision 1})
        "resume"
        (let [installed (app/resume! host "install-pending")
              removed (app/resume! host "remove-crash")]
          (prn {:installation-turn (:revision (:state installed))
                :removal-turn (:revision (:state removed))
                :statuses [(:status installed) (:status removed)]
                :active-revision (:revision (manager/capture! host))
                :packages (:packages (store/active-installation (:store host)))
                :historical-packages (count (store/records (:store host) :packages))
                :continuations (mapv :status (concat (store/continuations (:store host) "install-pending")
                                                     (store/continuations (:store host) "remove-crash")))})))
      (finally (app/close! host)))))
