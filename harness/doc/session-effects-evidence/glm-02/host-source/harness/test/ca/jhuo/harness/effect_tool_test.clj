(ns ca.jhuo.harness.effect-tool-test
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.effect-tool :as effect-tool]
            [ca.jhuo.harness.effects :as effects]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.pure-tool-test :as pure]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.support :refer [error-data manifest]]
            [ca.jhuo.harness.tasks :as tasks]
            [clojure.test :refer [deftest is testing]]))

(def append-source
  "(ns plugin (:require [clojure.string :as str]))
(defn step [{:keys [input results]}]
  (let [{:keys [path suffix]} input
        content (str (str/join \"\\n\" (map :text (get-in results [0 :result :lines]))) suffix)]
    (case (count results)
      0 {:type \"call\" :tool \"read\" :arguments {:path path}}
      1 {:type \"call\" :tool \"write\"
         :arguments {:path path :content content :expected_version (get-in results [0 :result :version])}}
      {:type \"done\" :output {:content content :status (or (get-in results [1 :result :status]) \"error\")}})))")

(def append-manifest
  {:format 1 :plugin-id "workflow/append" :kind "effect-tool" :tool-name "append_text"
   :description "Append a suffix to a small UTF-8 file using its current version." :entry "plugin/step"
   :input-schema (contracts/object-schema {:path contracts/text-schema :suffix contracts/text-schema} [:path :suffix])
   :output-schema (contracts/object-schema {:content contracts/text-schema :status contracts/text-schema} [:content :status])
   :effects ["read" "write"]
   :examples [{:input {:path "example.txt" :suffix " after"}
               :effects [{:tool "read" :arguments {:path "example.txt"}
                          :result {:path "example.txt" :version (files/sha256 "before") :instructions []
                                   :lines [{:number 1 :text "before"}] :total-lines 1 :truncated false :next-offset 0}}
                         {:tool "write" :arguments {:path "example.txt" :content "before after" :expected_version (files/sha256 "before")}
                          :result {:path "example.txt" :before-version (files/sha256 "before") :version (files/sha256 "before after")
                                   :changes [] :status "applied"}}]
               :output {:content "before after" :status "applied"}}]})

(deftest effect-manifest-and-step-contracts-do-not-grant-authority
  (let [registry (seed/task-registry) contract (tasks/resolve! registry append-manifest)]
    (is (= "effect-tool-v1" (:id contract)))
    (is (= "protocol-and-author-traces" (:validation-level contract)))
    (is (= "plugin/step" (:entry contract)))
    (is (not= (:suite-id contract)
              (:suite-id (tasks/resolve! registry (assoc append-manifest :effects ["read" "write" "exec"])))))
    (is (= :package/reserved-tool
           (:error/type (error-data #(tasks/resolve! registry (assoc append-manifest :tool-name "check_edn_config"))))))
    (doseq [decision [{:type "call" :tool "exec" :arguments {}}
                      {:type "call" :tool "read" :arguments []}
                      {:type "call" :tool "read" :arguments {} :output nil}
                      {:type "done" :output {:content "x" :status "ok"} :tool "read"}
                      {:type "unknown"}]]
      (is (= :effect/decision (:error/type (error-data #(effect-tool/decision! contract decision))))))
    (is (= :schema/invalid (:error/type (error-data #(effect-tool/decision! contract {:type "done" :output 42})))))
    (is (= :effect/history
           (:error/type (error-data #(effect-tool/input! contract {:input {:path "a" :suffix "b"}
                                                                   :results [{:tool "exec" :arguments {} :result {}}]})))))
    (is (map? (effect-tool/decision! contract {:type "done" :output {:content "x" :status "ok"}})))
    (let [bundle {:runtime {:root {:harness/tools {"read" {} "write" {}}}}}]
      (is (true? (effects/authorize! {:allow-tools ["read" "write"]} bundle (:effects contract))))
      (is (= :effect/denied (:error/type (error-data #(effects/authorize! {:allow-tools ["read"]} bundle (:effects contract))))))
      (is (= :effect/denied (:error/type (error-data #(effects/authorize! {:allow-tools ["read" "write"]}
                                                                                   (assoc-in bundle [:runtime :root :harness/tools "write" :package-id] "candidate")
                                                                                   (:effects contract)))))))))

(deftest effect-manifests-reject-undeclared-and-control-plane-calls
  (doseq [[label m code]
          [["wrong entry" (assoc append-manifest :entry "plugin/invoke") :package/manifest]
           ["missing effects" (dissoc append-manifest :effects) :schema/invalid]
           ["duplicate effects" (assoc append-manifest :effects ["read" "read" "write"]) :package/manifest]
           ["control plane" (assoc append-manifest :effects ["plugin_manager"]) :schema/invalid]
           ["recursive" (assoc append-manifest :effects ["append_text"]) :schema/invalid]
           ["trace missing" (update-in append-manifest [:examples 0] dissoc :effects) :package/manifest]
           ["undeclared trace" (assoc-in append-manifest [:examples 0 :effects 0 :tool] "exec") :package/manifest]
           ["trace extra field" (assoc-in append-manifest [:examples 0 :effects 0 :accept] true) :package/manifest]
           ["too many steps" (assoc-in append-manifest [:examples 0 :effects] (vec (repeat 33 (get-in append-manifest [:examples 0 :effects 0])))) :package/manifest]
           ["checker has effects" (assoc manifest :effects ["read"]) :schema/invalid]
           ["pure tool has effects" (assoc pure/tool-manifest :effects ["read"]) :schema/invalid]]]
    (testing label (is (= code (:error/type (error-data #(contracts/validate-manifest! m)))))))
  (doseq [config [{:allow-tools ["plugin_manager"]} {:allow-tools ["read" "read"]}
                  {:allow-tools ["read"] :secret "inline"} {:allow-tools #{"read"}}]]
    (is (= :effect/config (:error/type (error-data #(effects/configure! config)))))))
