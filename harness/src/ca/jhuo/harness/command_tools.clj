(ns ca.jhuo.harness.command-tools
  "Project commands use a writable workspace and a separate Linux profile.
  Command results and logs live outside that profile. Recovery never respawns."
  (:require [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.string :as str])
  (:import [java.nio.file Files Path LinkOption OpenOption]))

(def defaults
  {:command-timeout-ms 120000 :max-command-timeout-ms 300000
   :command-output-bytes 8388608 :command-inline-bytes 65536
   :command-memory-bytes 1073741824 :command-tasks 128
   :command-file-bytes 67108864})

(def statuses (conj process/statuses :unknown))
(def output-lines 200)
(def max-output-lines 2000)

(defn- present? [p] (Files/exists (files/path p) (make-array LinkOption 0)))

(defn- git-mounts [^Path root]
  (let [entry (.resolve root ".git")]
    (when (Files/isSymbolicLink entry) (workspace/fail! :command/git-metadata))
    (cond
      (Files/isDirectory entry (make-array LinkOption 0)) [{:source (str entry) :target (str entry)}]
      (Files/isRegularFile entry (make-array LinkOption 0))
      (let [text (str/trim (files/read-bounded entry 65536))
            dir (when (str/starts-with? text "gitdir: ")
                  (.toRealPath (.resolve root (subs text 8)) (make-array LinkOption 0)))
            _ (when-not dir (workspace/fail! :command/git-metadata))
            common-file (.resolve dir "commondir")
            common (if (present? common-file)
                     (.toRealPath (.resolve dir (str/trim (files/read-bounded common-file 65536))) (make-array LinkOption 0)) dir)]
        (when-not (and (present? (.resolve dir "HEAD")) (present? (.resolve common "objects")))
          (workspace/fail! :command/git-metadata))
        (mapv #(hash-map :source (str %) :target (str %)) [entry common dir]))
      :else [])))

(defn- mounting! [store-root workspace-root {:keys [source target]}]
  (when-not (and (string? source) (string? target) (.isAbsolute (files/path source))
                 (.isAbsolute (files/path target)) (not= "/" target)
                 (= (str (.normalize (files/path target))) target))
    (workspace/fail! :command/mount))
  (let [source (.toRealPath (files/path source) (make-array LinkOption 0))
        target (files/path target)]
    (when (or (.startsWith ^Path store-root source) (.startsWith source store-root)
              (.startsWith ^Path workspace-root source) (.startsWith source workspace-root)
              (.startsWith target workspace-root) (.startsWith ^Path workspace-root target)
              (some #(.startsWith target (files/path %)) ["/proc" "/dev"]))
      (workspace/fail! :command/mount))
    {:source (str source) :target (str target)}))

(defn open! [workspace store options]
  (let [limits (merge defaults (:limits options))
        _ (doseq [k (keys defaults)]
            (when-not (and (integer? (get limits k)) (<= 1 (get limits k) (dec Integer/MAX_VALUE)))
              (workspace/fail! :command/config {:reason (name k)})))
        root (:root workspace)
        store-root (.toRealPath (:root store) (make-array LinkOption 0))
        _ (when (or (.startsWith ^Path store-root root) (.startsWith ^Path root store-root))
            (workspace/fail! :command/store-in-workspace))
        ;; Distribution JDKs may link this file outside /usr. Bind only the
        ;; resolved file, as the pure worker does, rather than all host /etc.
        security-file (.resolve (files/path (System/getProperty "java.home")) "conf/security/java.security")
        security-file (when (present? security-file)
                        (.toRealPath security-file (make-array LinkOption 0)))
        system-paths (cond-> (vec (filter present? ["/usr" "/bin" "/lib" "/lib64"
                                      "/etc/alternatives" "/etc/ld.so.cache" "/etc/passwd" "/etc/group"
                                      "/etc/nsswitch.conf" "/etc/localtime" "/etc/ssl/certs"]))
                       (and security-file (not (.startsWith security-file (files/path "/usr"))))
                       (conj (str security-file)))
        mounts (mapv #(mounting! store-root root %) (concat (map #(hash-map :source % :target %) system-paths)
                                                           (:read-only-mounts options)))
        _ (when-not (= (count mounts) (count (distinct (map :target mounts)))) (workspace/fail! :command/mount))
        metadata (git-mounts root)
        _ (doseq [{:keys [source]} metadata
                  :let [source (.toRealPath (files/path source) (make-array LinkOption 0))]]
            (when (or (.startsWith store-root source) (.startsWith source store-root))
              (workspace/fail! :command/git-metadata)))
        environment (containment/launcher-environment)
        runtime {:workspace workspace :store store :limits limits :mounts mounts :git-mounts metadata
                 :environment environment :logs (files/mkdirs! (.resolve store-root "command-output"))}]
    ;; An old process can outlive its JVM. Reap before another session can write.
    (doseq [row (store/query store "SELECT data FROM commands WHERE status != 'settled'" [])
            :let [command (files/decode (:data row))]
            :when (= "exec" (:tool command))]
      (when-let [unit (get-in command [:tool/input :unit])]
        (when-not (re-matches #"cordure-command-[0-9a-f]{64}\.service" unit) (workspace/fail! :command/identity))
        (containment/ensure-stopped! unit environment)))
    runtime))

(defn prepare! [runtime command context]
  (workspace/check-context! context)
  (let [{:keys [argv cwd timeout_ms] :or {cwd "."}} (:arguments command)
        limit (get-in runtime [:limits :max-command-timeout-ms])
        timeout (or timeout_ms (get-in runtime [:limits :command-timeout-ms]))
        id (:command/id command)]
    (when-not (and (vector? argv) (seq argv) (every? #(and (string? %) (not (str/includes? % "\u0000"))) argv)
                   (seq (first argv)) (string? id))
      (workspace/fail! :command/arguments))
    (when-not (and (integer? timeout) (<= 1 timeout limit))
      (workspace/fail! :command/arguments
                       {:field "timeout_ms" :minimum 1 :maximum limit :provided timeout}))
    (workspace/target! (:workspace runtime) cwd true)
    {:argv argv :cwd cwd :timeout-ms timeout :execution-id id
     :unit (str "cordure-command-" (files/sha256 id) ".service")}))

(defn sandbox-args [runtime prepared]
  (let [root (str (get-in runtime [:workspace :root]))
        cwd (str (workspace/target! (:workspace runtime) (:cwd prepared) true))]
    (vec
     (concat
      ["/usr/bin/bwrap" "--unshare-all" "--unshare-user" "--disable-userns" "--die-with-parent"
       "--new-session" "--cap-drop" "ALL" "--clearenv"
       "--proc" "/proc" "--dev" "/dev"
       "--size" "268435456" "--tmpfs" "/tmp" "--dir" "/tmp/home"]
      (mapcat (fn [{:keys [source target]}] ["--ro-bind" source target]) (:mounts runtime))
      ["--bind" root root]
      (mapcat (fn [{:keys [source target]}] ["--ro-bind" source target])
              (sort-by (comp count :target) (:git-mounts runtime)))
      ["--chdir" cwd "--setenv" "PATH" "/usr/local/bin:/usr/bin:/bin"
       "--setenv" "HOME" "/tmp/home" "--setenv" "LANG" "C.UTF-8"
       "--setenv" "GIT_OPTIONAL_LOCKS" "0" "--"]
      (:argv prepared)))))

(defn launch-spec
  "Shared containment and output capture; callers own timeouts, locks and receipts."
  [{:keys [limits environment] :as runtime} prepared directory timeout cancelled?]
  (let [unit (:unit prepared)]
    {:argv (into (containment/service-args unit
                                         {:memory-bytes (:command-memory-bytes limits)
                                          :tasks (:command-tasks limits) :cpu-percent 100
                                          :file-bytes (:command-file-bytes limits) :open-files 256} timeout)
                 (sandbox-args runtime prepared))
     :environment environment :timeout-ms timeout
     :output-bytes (:command-output-bytes limits)
     :stdout-file (.resolve ^Path directory "stdout") :stderr-file (.resolve ^Path directory "stderr")
     :cancelled? cancelled? :stop! #(containment/stop! unit environment)}))

(defn- directory [runtime id]
  (.resolve ^Path (:logs runtime) (files/sha256 id)))

(defn- tail-text [text limit]
  (let [bytes (files/utf8 text)]
    (if (<= (alength bytes) limit) {:text text :truncated false}
        ;; UTF-8 replacement at the cut is explicit truncation, never a changed log.
        {:text (String. bytes (- (alength bytes) limit) limit java.nio.charset.StandardCharsets/UTF_8)
         :truncated true})))

(defn- command-binding [command] (files/digest (select-keys command [:command/id :tool :tool/input])))

(defn execute! [{:keys [workspace limits environment] :as runtime} command context]
  (let [mutex (:mutex workspace)]
    (locking mutex
      (workspace/check-context! context)
      (let [prepared (:tool/input command) id (:execution-id prepared)
            dir (directory runtime id)
            _ (when (present? dir) (workspace/fail! :command/already-started))
            _ (files/mkdirs! dir)
            timeout (min (:timeout-ms prepared)
                         (if-let [deadline (:deadline-ms context)] (max 1 (- deadline (System/currentTimeMillis))) Long/MAX_VALUE))
            unit (:unit prepared)
            result (process/run! (launch-spec runtime prepared dir timeout
                                               (or (:cancelled? context) (constantly false))))
            _ (containment/ensure-stopped! unit environment)
            inline (:command-inline-bytes limits)
            value (cond-> {:execution_id id :status (name (:status result)) :elapsed_ms (:elapsed-ms result)
                           :stdout (tail-text (:stdout result) (quot inline 2))
                           :stderr (tail-text (:stderr result) (quot inline 2))
                           :output_complete (= :exited (:status result)) :recovered false}
                    (some? (:exit result)) (assoc :exit_code (:exit result)))
            hashes (into {} (for [stream ["stdout" "stderr"] :when (present? (.resolve dir stream))]
                              [stream (files/sha256-file (.resolve dir stream))]))]
        (files/write-new! (.resolve dir "receipt.edn") (files/encode {:binding (command-binding command) :value value :hashes hashes}))
        (files/sync-directory! dir)
        (when-let [fault (:fault runtime)] (fault :command-receipt command))
        value))))

(defn recover! [{:keys [workspace environment] :as runtime} command _context]
  (let [mutex (:mutex workspace)]
    (locking mutex
      (let [{:keys [execution-id unit]} (:tool/input command)
            dir (directory runtime execution-id) receipt (.resolve dir "receipt.edn")]
        (containment/ensure-stopped! unit environment)
        (if (present? receipt)
          (let [record (files/decode (files/read-bounded receipt 1048576))]
            (when-not (and (= (:binding record) (command-binding command))
                           (every? (fn [[stream digest]]
                                     (= digest (files/sha256-file (.resolve dir (name stream))))) (:hashes record)))
              (workspace/fail! :command/receipt))
            (assoc (:value record) :recovered true))
          {:execution_id execution-id :status "unknown" :output_complete false :recovered true
           :reason "The interrupted command was not restarted. Inspect the workspace and logs before issuing a new command."})))))

(defn output! [runtime {:keys [execution_id stream offset limit]
                       :or {stream "stdout" offset 1 limit output-lines}} context]
  (workspace/check-context! context)
  (let [record (store/command (:store runtime) execution_id)
        command (:command record)]
    (when-not (and (= (get-in context [:state :session/id]) (:session-id record))
                   (= "exec" (:tool command)) (= execution_id (get-in command [:tool/input :execution-id]))
                   (#{"stdout" "stderr"} stream) (<= 1 limit max-output-lines))
      (workspace/fail! :command/output-access))
    (let [path (.resolve (directory runtime execution_id) stream)]
      (if-not (present? path)
        {:execution_id execution_id :stream stream :available false}
        (with-open [in (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
          (let [bound (get-in runtime [:limits :command-output-bytes]) bytes (.readNBytes in (int (inc bound)))]
            (when (> (alength bytes) bound) (workspace/fail! :command/output-limit))
            (merge {:execution_id execution_id :stream stream :available true
                    :settled (= :settled (:status record))
                    :output_complete (true? (get-in record [:result :result :output_complete]))}
                   (workspace/window (String. bytes java.nio.charset.StandardCharsets/UTF_8) offset limit
                                     (get-in runtime [:limits :command-inline-bytes])))))))))
