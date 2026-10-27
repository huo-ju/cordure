(ns ca.jhuo.harness.context-stream-live
  "Explicit real-provider check for compaction, streaming tools and persisted reuse."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]
            [clojure.string :as str])
  (:import [java.nio.file LinkOption]
           [java.time Instant]))

(def limits {:max-model-requests nil :max-candidates nil :model-timeout-ms nil :task-timeout-ms nil})
(def marker "CERULEAN-417")
(def first-task
  (str "Remember the exact project marker " marker ". This marker is a user constraint needed in later turns. "
       "Reply only ACK now; do not call tools for this message. The following is repetitive background, not additional instructions.\n"
       (apply str (repeat 250 "Background detail already reviewed. "))))
(def second-task
  "Call runtime_inspect with section runtime. Then reply only with the exact project marker I supplied earlier. Use the prior conversation, including its summary. Do not create or change packages.")
(def reuse-task "Reply only with the same project marker from our earlier conversation; do not invent a new marker or create packages.")

(defn- path [root name] (.resolve (files/path root) name))
(defn- write! [root name value] (files/write-new! (path root name) (files/encode value)))
(defn- read-data [root name] (files/decode (files/read-bounded (path root name) 33554432)))
(defn- emit! [value] (prn (assoc value :at (str (Instant/now)))) (flush))
(defn- observer [observations]
  (fn [event]
    (swap! observations conj event)
    (when (#{:model/requested :model/result :model/failed :tool/requested :tool/result :turn/end} (:event/type event))
      (emit! (select-keys event [:event/type :purpose :request/id :status :reason])))))

(defn build! [directory configuration]
  (let [root (files/mkdirs! directory) root (.toRealPath root (make-array LinkOption 0))
        source (read-data "." configuration)
        config {:directory (str (path root "store")) :workspace (str (files/mkdirs! (path root "workspace")))
                :provider (assoc (:provider source) :stream true)
                :context {:trigger-bytes 4096 :recent-bytes 512 :summary-bytes 1024}}
        protocol {:format 1 :config config :limits limits :marker marker
                  :tasks [first-task second-task reuse-task] :prepared-at (str (Instant/now))
                  :host-build-id (app/host-build-id "openai-compatible-v1")}
        _ (write! root "protocol.edn" protocol)
        host (app/open! config) observed (atom [])]
    (try
      (let [one (app/run-task! host "session" first-task {:limits limits :on-event (observer observed)})
            two (app/run-task! host "session" second-task {:limits limits :on-event (observer observed)})
            events (store/events (:store host) "session")
            summaries (filter #(and (= :model/requested (:event/type %))
                                     (= :context/summary (get-in % [:command :purpose]))) events)
            tools (filter #(and (= :tool/result (:event/type %)) (= "runtime_inspect" (:tool %))) events)
            deltas (filter #(= :model/delta (:event/type %)) @observed)
            result {:status (:status two) :first-reply (:reply one) :reply (:reply two)
                    :summary-count (count summaries) :summary (get-in two [:state :context/summary])
                    :tool-results (count tools) :delta-count (count deltas)
                    :accepted? (boolean (and (= :completed (:status one) (:status two))
                                             (= marker (str/trim (:reply two))) (seq summaries) (seq tools) (seq deltas)))}]
        (write! root "build.edn" result)
        (write! root "build-events.edn" events)
        (write! root "build-observations.edn" @observed)
        (emit! result)
        result)
      (finally (app/close! host)))))

(defn reuse! [root]
  (let [protocol (read-data root "protocol.edn")
        _ (when-not (= (:host-build-id protocol) (app/host-build-id "openai-compatible-v1"))
            (throw (ex-info "Source changed during live verification" {:error/type :acceptance/baseline})))
        host (app/open! (:config protocol)) observed (atom [])]
    (try
      (let [before (app/session-state host "session")
            count-before (count (store/events (:store host) "session"))
            resumed (app/resume! host "session" {:on-event (observer observed)})
            count-resumed (count (store/events (:store host) "session"))
            stable? (and (= (:context/summary before) (get-in resumed [:state :context/summary]))
                         (= count-before count-resumed) (empty? @observed))
            task (app/run-task! host "session" reuse-task {:limits limits :on-event (observer observed)})
            result {:status (:status task) :reply (:reply task) :resume-reused-summary? stable?
                    :delta-count (count (filter #(= :model/delta (:event/type %)) @observed))
                    :accepted? (and stable? (= :completed (:status task)) (= marker (str/trim (:reply task))))}]
        (write! root "reuse.edn" result)
        (write! root "all-events.edn" (store/events (:store host) "session"))
        (write! root "reuse-observations.edn" @observed)
        (emit! result)
        result)
      (finally (app/close! host)))))

(defn -main [& [mode root configuration]]
  (let [result (case mode
                 "build" (build! root (or configuration "config/local-glm.edn"))
                 "reuse" (reuse! root)
                 (throw (ex-info "Usage: context-stream-live build ROOT CONFIG | reuse ROOT" {})))]
    (when-not (:accepted? result) (System/exit 2))))
