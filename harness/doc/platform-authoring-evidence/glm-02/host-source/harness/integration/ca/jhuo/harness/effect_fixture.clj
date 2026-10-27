(ns ca.jhuo.harness.effect-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.effect-tool-test :as data]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store])
  (:import [java.nio.file Files LinkOption]))

(defn open!
  ([directory] (open! directory {}))
  ([directory options]
   (app/open!
    (merge {:directory (str (.resolve (files/path directory) "store"))
            :workspace (str (files/mkdirs! (.resolve (files/path directory) "workspace")))
            :coding {} :effects {:allow-tools ["read" "write" "exec" "exec_output"]}
            :allowed-paths ["config.edn"] :model-build-id "effect-fixture-v1"
            :model-plugin
            {:plugin/id :test/effect :program seed/empty-program :handlers {}
             :contributions {:model {:target :harness/models :value {:key :scripted :value {:adapter :test/call}}}}
             :adapters {:test/call
                        (fn [{:keys [command]}]
                          (let [message (last (:messages command))]
                            (if (= :tool (:role message))
                              {:type :final :content (pr-str (:content message))}
                              (merge {:type :tool-call :call/id (:request/id command)} (files/decode (:content message))))))}}}
           options))))

(defn candidate! [host session manifest source]
  (let [saved (app/operate! host (str session "-save") {:action "save_package" :manifest manifest :source source})
        package-id (get-in saved [:result :package-id])
        check (when package-id
                (app/operate! host (str session "-validate")
                              {:action "validate_package" :package-id package-id
                               :expected-revision (:revision (manager/capture! host))}))]
    {:package-id package-id :save saved :check (:result check)}))

(defn install! [host session {:keys [package-id check]}]
  (app/operate! host session {:action "install_package" :package-id package-id :evaluation-id (:id check)
                             :expected-revision (:revision (manager/capture! host))}))

(defn invoke!
  ([host session tool arguments] (invoke! host session tool arguments {}))
  ([host session tool arguments options]
   (app/run-task! host session (pr-str {:tool tool :arguments arguments}) options)))

(defn- halt! [directory stage]
  (files/write-new! (.resolve (files/path directory) "crash.edn") (pr-str {:stage stage}))
  (.halt (Runtime/getRuntime) 67))

(defn- watch-exec! [directory stage]
  (doto
   (Thread.
    ^Runnable
    (fn []
      (let [marker (.resolve (files/path directory) "workspace/counter")
            until (+ (System/currentTimeMillis) 15000)]
        (loop []
          (cond
            (and (Files/exists marker (make-array LinkOption 0)) (pos? (Files/size marker))) (halt! directory stage)
            (> (System/currentTimeMillis) until) (.halt (Runtime/getRuntime) 68)
            :else (do (Thread/sleep 10) (recur)))))))
   (.setDaemon true) (.start)))

(defn -main [& [directory mode stage interruption]]
  (let [host (open! directory)
        step (if (= stage "exec-running") 0 1)
        options (cond-> {}
                  (= mode "crash")
                  (assoc :context {:effect-hook
                                   (fn [boundary data]
                                     (when (= step (:step data))
                                       (cond
                                         (and (= stage "decision") (= boundary :effect-after-decision)) (halt! directory stage)
                                         (and (= stage "requested") (= boundary :effect-before-execute)) (halt! directory stage)
                                         (and (= stage "published") (= boundary :effect-after-execute)) (halt! directory stage)
                                         (and (= stage "exec-running") (= boundary :effect-before-execute)) (watch-exec! directory stage))))})
                  (= interruption "cancel") (assoc :cancelled? (constantly true))
                  (= interruption "deadline") (assoc :clock (constantly Long/MAX_VALUE)))
        record store/record-event!]
    (try
      (with-redefs [store/record-event!
                    (fn [s session event]
                      (let [result (record s session event)]
                        (when (and (= mode "crash") (= stage "settled")
                                   (= :effect/result (:event/type event)) (= "write" (:tool event)))
                          (halt! directory stage))
                        result))]
        (let [result
              (case mode
                "crash" (invoke! host "flow" (if (= stage "exec-running") "run_effect" "append_text")
                                 (if (= stage "exec-running") {} {:path "target" :suffix " after"}) options)
                "reuse" (invoke! host "reuse" "append_text" {:path "target" :suffix " again"})
                "resume" (app/resume! host "flow" options)
                "install" (let [candidate (candidate! host "v1" data/append-manifest data/append-source)]
                            (when-not (= :accept (get-in candidate [:check :decision]))
                              (throw (ex-info "Fixture installation failed" candidate)))
                            (install! host "install" candidate)))]
          (prn (select-keys result [:status :reason :reply]))))
      (finally (app/close! host)))))
