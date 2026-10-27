(ns ca.jhuo.harness.effect-boundary-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.effect-fixture :as fixture]
            [ca.jhuo.harness.effect-tool-test :as data]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.test :refer [deftest is testing]]))

(deftest ordinary-hook-failure-settles-known-effects-and-lower-step-budget-prevents-a-write
  (let [directory (temp-dir) host (fixture/open! directory)]
    (try
      (let [candidate (fixture/candidate! host "candidate" data/append-manifest data/append-source)]
        (is (= :accept (get-in candidate [:check :decision])))
        (is (= :completed (:status (fixture/install! host "install" candidate)))))
      (doseq [[stage expected] [[:effect-before-execute "before"] [:effect-after-execute "before after"]]]
        (testing stage
          (let [path (name stage)
                _ (files/write-new! (.resolve directory (str "workspace/" path)) "before")
                result (fixture/invoke! host path "append_text" {:path path :suffix " after"}
                                        {:context {:effect-hook (fn [boundary data]
                                                                  (when (and (= stage boundary) (= 1 (:step data)))
                                                                    (throw (ex-info "Known failure" {:error/type :test/fault}))))}})
                facts (store/events (:store host) path)]
            (is (= :test/fault (get-in (files/decode (:reply result)) [:error :code])))
            (is (= expected (slurp (str (.resolve directory (str "workspace/" path))))))
            (is (= (:state result) (agent/replay nil facts)))
            (is (empty? (store/query (:store host) "SELECT id FROM commands WHERE status!='settled'" []))))))
      (files/write-new! (.resolve directory "workspace/bounded") "before")
      (let [result (fixture/invoke! host "bounded" "append_text" {:path "bounded" :suffix " after"}
                                    {:limits {:max-effect-steps 1}})
            facts (store/events (:store host) "bounded")]
        (is (= :effect/step-limit (get-in (files/decode (:reply result)) [:error :code])))
        (is (= "before" (slurp (str (.resolve directory "workspace/bounded")))))
        (is (= ["read"] (mapv :tool (filter #(= :effect/result (:event/type %)) facts)))))
      (finally (app/close! host)))))
