(ns ca.jhuo.harness.crash-fixture
  "Child JVM used only by abrupt-process recovery tests. Runtime.halt bypasses
  finally blocks, connection close and shutdown hooks at the chosen boundary."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.p2-demo :as demo]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.worker :as worker]
            [clojure.string :as str]))

(defn- halt! [directory stage & [extra]]
  (files/write-new! (.resolve (files/path directory) "crash-marker.edn")
                    (pr-str (merge {:stage stage} extra)))
  (.halt (Runtime/getRuntime) 67))

(defn- wait-for-worker-and-halt! [directory stage unit run-process]
  (doto
   (Thread.
    ^Runnable
    (fn []
      (let [until (+ (System/currentTimeMillis) 8000)]
        (loop []
          (let [status (run-process {:argv ["/usr/bin/systemctl" "--user" "show" unit "--property=ActiveState" "--value"]
                                    :timeout-ms 1000 :output-bytes 4096})]
            (cond
              (= "active" (str/trim (:stdout status)))
              (halt! directory stage {:unit unit :unit-state :active})
              (> (System/currentTimeMillis) until)
              (.halt (Runtime/getRuntime) 68)
              :else (do (Thread/sleep 10) (recur))))))))
    (.setDaemon true) (.start)))

(defn- open-host [directory stage]
  (let [saved (with-open [s (store/open! directory)] (:config (store/active-installation s)))
        workspace (or (:workspace saved) (demo/prepare-workspace! (str directory "-workspace")))
        model (demo/model-plugin {:reject-first? false})
        adapter (get-in model [:adapters :demo/scripted])
        model (assoc-in model [:adapters :demo/scripted]
                        (fn [request]
                          (when (= :model-request stage)
                            (files/write-new! (.resolve (files/path directory) "model-effect.edn")
                                              (pr-str (select-keys (:command request) [:command/id :request/id :attempt])))
                            (halt! directory stage))
                          (adapter request)))]
    (demo/open-demo!
     directory
     (merge saved
      {:model-plugin model :model-build-id "crash-fixture-v1" :coding {} :workspace workspace
      :fault (fn [boundary]
               (when (= stage (case boundary :after-prepare :publication-prepared
                                      :before-commit :publication-before-commit
                                      :after-commit :publication-committed nil))
                 (halt! directory stage)))}))))

(defn- task! [host directory mode stage]
  (let [before (fn [command]
                 (when (and (= "prepare" mode) (= "install_package" (get-in command [:arguments :action])))
                   (throw (ex-info "Prepared publication fixture" {:error/type :test/prepared})))
                 (when (and (= :continuation-request stage) (= :model/request (:command/type command))
                            (= 1 (:revision (app/session-state host "crash"))))
                   (halt! directory stage)))
        ;; A prepared store is copied across many slow crash scenarios; this
        ;; test-only deadline is not the real-model acceptance budget.
        options (cond-> {:before-execute before}
                  (= "prepare" mode) (assoc :limits {:task-timeout-ms 3600000}))]
    (if (seq (store/events (:store host) "crash"))
      (app/resume! host "crash" options)
      (app/run-task! host "crash" "Task A direct check" options))))

(defn -main [& [directory mode stage-text]]
  (let [stage (when (= "crash" mode) (keyword stage-text))
        host (open-host directory stage)
        write-new files/write-new! put-record store/put-record! append-event store/append-event!
        insert-installation store/insert-installation! invoke-worker worker/invoke! run-process process/run!
        watching (atom false)]
    (try
      (with-redefs
        [files/write-new!
         (fn [path content]
           (let [result (write-new path content)]
             (when (and (= :package-writing stage) (= "plugin.clj" (str (.getFileName (files/path path))))
                        (str/includes? (str path) ".saving-"))
               (halt! directory stage))
             result))
         store/put-record!
         (fn [s table id value]
           (when (and (= :package-published stage) (= :packages table)) (halt! directory stage))
           (let [result (put-record s table id value)]
             (when (and (= :evaluation-recorded stage) (= :evaluations table)) (halt! directory stage))
             result))
         store/insert-installation!
         (fn [s value]
           (let [result (insert-installation s value)]
             (when (= :publication-transaction stage) (halt! directory stage))
             result))
         store/append-event!
         (fn [s session event]
           (when (and (= :activation-before-end stage) (= :turn/end (:event/type event))
                      (= :runtime-updated (:reason event)))
             (halt! directory stage))
           (let [result (append-event s session event)]
             (when (or (and (= :continuation-pending stage) (= :turn/end (:event/type event))
                             (= :runtime-updated (:reason event)))
                       (and (= :continuation-claim stage) (= :continuation/claimed (:event/type event))))
               (halt! directory stage))
             result))
         worker/invoke!
         (fn [runtime s package input context]
           (let [validation? (str/includes? (:request/id context) "/case/")]
             (when (or (and (= :validation-worker stage) validation?)
                       (and (= :pure-tool-worker stage) (not validation?)))
               (reset! watching true)))
           (invoke-worker runtime s package input context))
         process/run!
         (fn [options]
           (let [unit (some #(when (str/starts-with? (str %) "--unit=cordure-worker-")
                              (subs (str %) 7)) (:argv options))]
             (when (and unit (compare-and-set! watching true false))
               (wait-for-worker-and-halt! directory stage unit run-process)))
           (run-process options))]
        (try
          (let [result (task! host directory mode stage)
                state (app/session-state host "crash")]
            (prn {:status (:status result) :revision (:revision (store/active-installation (:store host)))
                  :coding-tools (get-in (manager/inspect host (manager/capture! host) "workspace") [:coding :tools])
                  :model-requests (:model-requests state) :candidate-count (:candidate-count state)}))
          (catch clojure.lang.ExceptionInfo e
            (if (= :test/prepared (:error/type (ex-data e))) (prn {:status :prepared}) (throw e)))))
      (finally (app/close! host)))))
