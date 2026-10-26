(ns ca.jhuo.harness.cli-contract-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.cli :as cli]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]))

(deftest rollback-preserves-the-management-command-contract
  ;; A help/argument-parser refactor must preserve the existing management
  ;; payload. This caught a real model patch whose own help tests all passed.
  (doseq [plugin-id [nil "checker/a"]]
    (testing (str "plugin-id=" plugin-id)
      (let [extra {:limits {:max-model-requests 1} :required-capabilities []}
            config (assoc extra :directory "unused-store")
            received (atom nil) closed (atom [])
            output
            (with-redefs [files/read-bounded (fn [_ _] (pr-str config))
                          app/open! (fn [_] ::host)
                          manager/capture! (fn [_] {:revision 9})
                          app/operate! (fn [host session arguments options]
                                         (reset! received [host session arguments options])
                                         {:status :completed :result {:revision 10}})
                          app/close! (fn [host] (swap! closed conj host))]
              (with-out-str
                (apply cli/-main (cond-> ["rollback" "config.edn" "session-a" "3"]
                                  plugin-id (conj plugin-id)))))]
        (is (= [::host "session-a"
                (cond-> {:action "rollback" :target-revision 3 :expected-revision 9}
                  plugin-id (assoc :plugin-id plugin-id)) extra]
               @received))
        (is (= {:status :completed :result {:revision 10}} (edn/read-string output)))
        (is (= [::host] @closed))))))
