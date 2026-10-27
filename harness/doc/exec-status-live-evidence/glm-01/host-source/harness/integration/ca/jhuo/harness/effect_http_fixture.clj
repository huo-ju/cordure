(ns ca.jhuo.harness.effect-http-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.effect-fixture :as fixture]
            [ca.jhuo.harness.files :as files]))

(defn -main [& [directory mode url]]
  (let [host (fixture/open! directory {:effects nil})]
    (try
      (let [result
            (if (= mode "crash")
              (fixture/invoke! host "http-crash" "http_flow" {:url url :path "after-crash"}
                               {:context {:effect-hook
                                          (fn [stage data]
                                            (when (and (= :effect-after-execute stage) (= 0 (:step data)))
                                              (files/write-new! (.resolve (files/path directory) "http-crash.edn") "{:sent true}")
                                              (.halt (Runtime/getRuntime) 67)))}})
              (app/resume! host "http-crash"))]
        (prn (select-keys result [:status :reply])))
      (finally (app/close! host)))))
