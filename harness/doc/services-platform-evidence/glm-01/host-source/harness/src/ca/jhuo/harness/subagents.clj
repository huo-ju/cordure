(ns ca.jhuo.harness.subagents
  "Child agents receive explicit snapshots, separate workspaces/stores, and grants.
  A child has no platform configuration, so spawning does not recursively delegate."
  (:refer-clojure :exclude [run!])
  (:require [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]
            [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption]))

(def budget-keys #{:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms})
(def unbounded-budgets (zipmap budget-keys (repeat nil)))
(defn- fail! [code] (throw (ex-info "Sub-agent configuration rejected" {:error/type code})))

(defn- relative-path? [path]
  (and (string? path) (<= 1 (count path) 4096) (not (.isAbsolute (files/path path)))
       (not (str/includes? path "\u0000"))
       (not-any? #{"" "." ".."} (str/split path #"/" -1))))

(defn configure! [options parent]
  (when-not (and (map? options) (= #{:profiles} (set (keys options)))
                 (map? (:profiles options)) (<= (count (:profiles options)) 32))
    (fail! :agent/config))
  (doseq [[name profile] (:profiles options)]
    (when-not (and (string? name) (re-matches #"[A-Za-z][A-Za-z0-9_-]{0,63}" name)
                   (map? profile) (every? #{:instructions :input-paths :output-paths :coding? :effects :limits} (keys profile))
                   (string? (:instructions profile)) (<= (count (:instructions profile)) 16384)
                   (boolean? (:coding? profile)) (or (not (:coding? profile)) (:coding parent))
                   (every? #(and (vector? %) (<= (count %) 128) (every? relative-path? %)
                                  (= (count %) (count (distinct %))))
                           [(:input-paths profile) (:output-paths profile)])
                   (vector? (:effects profile)) (every? string? (:effects profile))
                   (= (count (:effects profile)) (count (distinct (:effects profile)))))
      (fail! :agent/profile))
    (when-not (set/subset? (set (:effects profile)) (set (get-in parent [:effects :allow-tools])))
      (fail! :agent/grant))
    (when (and (not (:coding? profile)) (seq (disj (set (:effects profile)) "http_request")))
      (fail! :agent/grant))
    (when (contains? profile :limits)
      (when-not (and (map? (:limits profile)) (every? budget-keys (keys (:limits profile)))
                     (every? #(or (nil? %) (and (integer? %) (<= 1 % 1000000000000))) (vals (:limits profile))))
        (fail! :agent/budget))))
  options)

(defn prepare! [config parent profile-name task context]
  (let [profile (or (get-in config [:profiles profile-name]) (fail! :agent/profile))]
    (when-not (and (string? task) (<= 1 (alength (files/utf8 task)) 262144)) (fail! :agent/input))
    (let [snapshot (files/snapshot (:workspace parent) (:input-paths profile) 4194304 [""])
          child-config
          (cond-> (select-keys parent [:provider :model-build-id :context])
            true (assoc :allowed-paths (vec (distinct (concat (:input-paths profile) (:output-paths profile))))
                        :instructions (:instructions profile))
            (:coding? profile) (assoc :coding (dissoc (:coding parent) :initial-instructions))
            (seq (:effects profile))
            (assoc :effects (cond-> {:allow-tools (:effects profile)}
                              (contains? (set (:effects profile)) "http_request")
                              (assoc :http (get-in parent [:effects :http])))))]
      {:task task :config child-config :snapshot snapshot :snapshot-digest (files/digest snapshot)
       :output-paths (:output-paths profile)
       :limits (merge unbounded-budgets (select-keys (:limits context) budget-keys) (:limits profile))})))

(defn- write-snapshot! [workspace snapshot]
  (doseq [{:keys [path content]} snapshot]
    (when-not (relative-path? path) (fail! :agent/snapshot))
    (let [destination (.resolve workspace path)]
      (files/mkdirs! (.getParent destination))
      (files/write-new! destination content)))
  (files/sync-directory! workspace))

(defn- artifacts [workspace paths directory attempt]
  (let [present (filterv #(Files/exists (.resolve workspace %) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])) paths)]
    {:files (mapv (fn [{:keys [path content]}]
                    (let [target (files/mkdirs! (.resolve directory (str "artifacts-" attempt)))]
                      (files/write-new! (.resolve target (files/sha256 path)) content)
                      {:path path :sha256 (files/sha256 content) :bytes (alength (files/utf8 content))}))
                  (files/snapshot workspace present 524288 [""]))
     :missing (vec (remove (set present) paths))}))

(defn- reply-preview [text]
  (let [end (.offsetByCodePoints ^String text 0 (min 16384 (.codePointCount ^String text 0 (count text))))]
    {:reply (subs text 0 end) :reply-truncated (< end (count text))}))

(defn reap! [_job directory]
  (let [child-store (.resolve directory "agent/store")]
    (when (Files/isRegularFile (.resolve child-store "harness.sqlite") (make-array LinkOption 0))
      (with-open [s (store/open-records! child-store)]
        (doseq [{:keys [data]} (store/query s "SELECT data FROM commands WHERE status != 'settled'" [])
                :let [command (files/decode data) unit (get-in command [:tool/input :unit])]
                :when (and (= "exec" (:tool command)) unit)]
          (when-not (re-matches #"cordure-command-[0-9a-f]{64}\.service" unit) (fail! :agent/command-identity))
          (containment/ensure-stopped! unit (containment/launcher-environment)))))))

(defn run!
  "The injected host API keeps this module independent of app/manager assembly."
  [api job signal directory]
  (let [{:keys [task config snapshot snapshot-digest output-paths limits]} (:prepared job)
        child-root (.resolve directory "agent") workspace (.resolve child-root "workspace")
        store-directory (.resolve child-root "store") session (str "child-" (files/sha256 (:job/id job)))
        _ (when-not (= snapshot-digest (files/digest snapshot)) (fail! :agent/snapshot))
        _ (if (:resume? job)
            (when-not (Files/isRegularFile (.resolve store-directory "harness.sqlite") (make-array LinkOption 0))
              (fail! :agent/resume-store))
            (do (files/mkdirs! workspace) (write-snapshot! workspace snapshot)))
        child ((:open! api) (assoc config :directory (str store-directory) :workspace (str workspace)))
        log-path (.resolve directory (str "events-" (:attempt job))) total (atom 0)]
    (try
      (with-open [log (FileChannel/open log-path (into-array OpenOption [StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE]))]
        (let [on-event
              (fn [event]
                (let [bytes (files/utf8 (str (files/encode (select-keys event [:event/type :event/id :event/seq :request/id :turn/id])) "\n"))]
                  (when (<= (swap! total + (alength bytes)) 1048576)
                    (let [buffer (ByteBuffer/wrap bytes)] (while (.hasRemaining buffer) (.write log buffer))))))
              options {:limits limits :cancelled? #(deref signal) :on-event on-event}
              result (if (:resume? job) ((:resume! api) child session options)
                         ((:run! api) child session task options))
              reply (or (:reply result) "")
              _ (files/write-new! (.resolve directory (str "reply-" (:attempt job))) reply)
              outputs (try (artifacts workspace output-paths directory (:attempt job))
                           (catch Exception e {:files [] :artifact-error (or (:error/type (ex-data e)) :agent/artifacts)}))]
          (.force log true)
          {:status (cond @signal "cancelled" (:artifact-error outputs) "failed"
                         (= :completed (:status result)) "completed" :else "failed")
           :result (merge {:session/id session :store (str store-directory) :workspace (str workspace)
                           :status (:status result) :reason (:reason result)
                           :source-snapshot snapshot-digest :events-truncated (> @total 1048576)}
                          (reply-preview reply) outputs)}))
      (finally ((:close! api) child)))))
