(ns ca.jhuo.harness.coding-crash-fixture
  "Abrupt exits at real file/process boundaries; no mock filesystem or shell."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.command-tools :as commands]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]))

(defn- halt! [directory stage]
  (files/write-new! (.resolve directory "crash.edn") (pr-str {:stage stage}))
  (.halt (Runtime/getRuntime) 67))

(defn- model [stage]
  {:plugin/id :test/coding-crash-model :program seed/empty-program :handlers {}
   :contributions {:model {:target :harness/models :value {:key :scripted :value {:adapter :test/model}}}}
   :adapters
   {:test/model
    (fn [{:keys [command]}]
      (let [results (filterv #(= :tool (:role %)) (:messages command))
            call (fn [name arguments] {:type :tool-call :tool name :call/id (str "call-" (count results))
                                       :arguments arguments})]
        (cond
          (and (empty? results) (str/starts-with? (name stage) "exec"))
          (call "exec" {:argv ["/bin/sh" "-c"
                                (str "printf 'once\\n' >> counter; printf 'retained\\n'; "
                                     (if (= stage :exec-running) "sleep 60" "exit 0"))]})
          (and (empty? results) (= stage :write-request))
          (call "write" {:path "created.txt" :expected_version "absent" :content "created"})
          (empty? results) (call "read" {:path "code.clj"})
          (and (= 1 (count results)) (str/starts-with? (name stage) "edit"))
          (call "edit" {:path "code.clj" :expected_version (get-in (first results) [:content :version])
                         :edits [{:old_text "(+ 1 2)" :new_text "(+ 1 3)"}]})
          :else {:type :final :content "Recorded tool result inspected."})))}})

(defn- watch-and-halt! [directory stage]
  (doto
   (Thread.
    ^Runnable
    (fn []
      (let [until (+ (System/currentTimeMillis) 10000)
            marker (.resolve directory "workspace/counter")]
        (loop []
          (cond
            (and (Files/exists marker (make-array LinkOption 0)) (pos? (Files/size marker)))
            (halt! directory stage)
            (> (System/currentTimeMillis) until) (.halt (Runtime/getRuntime) 68)
            :else (do (Thread/sleep 10) (recur)))))))
   (.setDaemon true) (.start)))

(defn -main [& [directory mode stage-text interruption]]
  (let [directory (files/path directory) stage (keyword stage-text)
        crashing? (= "crash" mode)
        root (files/mkdirs! (.resolve directory "workspace"))
        _ (when crashing? (files/write-new! (.resolve root "code.clj") "(+ 1 2)\n"))
        host (app/open! (cond-> {:directory (str (.resolve directory "store"))
                                 :model-plugin (model stage) :model-build-id "coding-crash-fixture-v1"}
                          crashing? (assoc :workspace (str root) :coding {})))
        mutate workspace/mutate! execute commands/execute! record store/record-event!
        options (cond-> {:before-execute
                         (fn [command]
                           (when crashing?
                             (cond
                               (or (and (= stage :write-request) (= "write" (:tool command)))
                                   (and (= stage :edit-request) (= "edit" (:tool command)))
                                   (and (= stage :exec-request) (= "exec" (:tool command))))
                               (halt! directory stage)
                               (and (= stage :exec-running) (= "exec" (:tool command)))
                               (watch-and-halt! directory stage))))}
                  (= "cancel" interruption) (assoc :cancelled? (constantly true))
                  (= "deadline" interruption) (assoc :clock (constantly Long/MAX_VALUE)))]
    (try
      (with-redefs
       [workspace/mutate!
        (fn [ws prepared context recovering?]
          (mutate (cond-> ws
                    (and crashing? (= stage :edit-published))
                    (assoc :fault (fn [boundary _]
                                    (when (= :workspace-published boundary) (halt! directory stage)))))
                  prepared context recovering?))
        commands/execute!
        (fn [runtime command context]
          (execute (cond-> runtime
                     (and crashing? (= stage :exec-receipt))
                     (assoc :fault (fn [boundary _]
                                     (when (= :command-receipt boundary) (halt! directory stage)))))
                   command context))
        store/record-event!
        (fn [s session event]
          (let [value (record s session event)]
            (when (and crashing? (= stage :exec-settled) (= :tool/result (:event/type event))
                       (= "exec" (:tool event)))
              (halt! directory stage))
            value))]
       (let [result (if crashing? (app/run-task! host "crash" "Execute the coding tool." options)
                        (app/resume! host "crash" options))]
         (prn (select-keys result [:status :reason]))))
      (finally (app/close! host)))))
