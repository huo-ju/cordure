(ns ca.jhuo.harness.worker
  "Linux worker adapter: one systemd cgroup and bubblewrap namespace per call."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.effect-tool :as effect-tool]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.tasks :as tasks]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute]
           [java.util UUID]))

(defn- failure [code & [details]]
  (throw (ex-info "Worker execution failed" (merge {:error/type code} details))))

(defn- native-libraries [jre]
  (let [targets (mapv #(str (.resolve jre %))
                      ["bin/java" "lib/server/libjvm.so" "lib/libjava.so"
                       "lib/libnet.so" "lib/libnio.so" "lib/libzip.so" "lib/libjimage.so"])
        result (process/run! {:argv (into ["/usr/bin/ldd"] targets)
                              :timeout-ms 10000 :output-bytes 65536})]
    (when-not (zero? (or (:exit result) -1)) (failure :worker/native-libraries))
    (->> (re-seq #"/[^\s():]+" (:stdout result))
         distinct sort
         (remove #(str/starts-with? % (str jre)))
         (mapv (fn [destination]
                 {:source (str (.toRealPath (files/path destination) (make-array LinkOption 0)))
                  :destination destination})))))

(defn runtime!
  "Build and identify the trusted runtime. No candidate source is loaded.
  Availability is checked separately by probe! before enabling package calls."
  [directory]
  (let [jre (.toRealPath (files/path (System/getProperty "java.home")) (make-array LinkOption 0))
        jars (->> (str/split (System/getProperty "java.class.path")
                            (re-pattern java.io.File/pathSeparator))
                  (filter #(re-find #"/(?:clojure-[0-9]|spec\.alpha-|core\.specs\.alpha-|data\.json-).*\.jar$" %))
                  sort vec)
        _ (when-not (= 4 (count jars)) (failure :worker/classpath {:count (count jars)}))
        bootstrap (slurp (io/resource "ca/jhuo/harness/worker-bootstrap.clj"))
        security-file (.toRealPath (.resolve jre "conf/security/java.security") (make-array LinkOption 0))
        libraries (cond-> (native-libraries jre)
                    (not (.startsWith security-file jre))
                    (conj {:source (str security-file) :destination (str security-file)}))
        identity {:protocol 1 :bootstrap (files/sha256 bootstrap)
                  :launcher (files/sha256 (slurp (io/resource "ca/jhuo/harness/worker.clj")))
                  :process (files/sha256 (slurp (io/resource "ca/jhuo/harness/process.clj")))
                  :containment (files/sha256 (slurp (io/resource "ca/jhuo/harness/containment.clj")))
                  :java-version (System/getProperty "java.runtime.version")
                  :jre (mapv (fn [p] [p (files/sha256-file (.resolve jre p))])
                             ["bin/java" "lib/modules" "lib/server/libjvm.so"])
                  :jars (mapv (fn [p] [(str (.getFileName (files/path p))) (files/sha256-file p)]) jars)
                  :native (mapv (fn [lib] [(:destination lib) (files/sha256-file (:source lib))]) libraries)
                  :limits (select-keys contracts/limits
                                       [:worker-memory-bytes :worker-tasks :worker-cpu-percent])}
        runtime-id (str "worker-" (files/digest identity))
        root (files/mkdirs! (.resolve (files/path directory) runtime-id))
        script (.resolve root "bootstrap.clj")]
    (if (Files/exists script (make-array LinkOption 0))
      (when-not (= bootstrap (files/read-bounded script 65536)) (failure :worker/runtime-corrupt))
      (do (files/write-new! script bootstrap) (files/sync-directory! root)))
    {:id runtime-id :identity identity :jre (str jre) :jars jars :libraries libraries
     :bootstrap (str script) :limits contracts/limits :environment (containment/launcher-environment)}))

(defn- service-args [unit limits timeout-ms]
  (containment/service-args unit {:memory-bytes (:worker-memory-bytes limits)
                                :tasks (:worker-tasks limits) :cpu-percent (:worker-cpu-percent limits)
                                :file-bytes (:worker-output-bytes limits)} timeout-ms))

(defn- stop-service! [unit environment]
  (containment/stop! unit environment))

(defn- sandbox-args [{:keys [jre jars libraries bootstrap]} package-directory]
  (let [mounted-jars (map-indexed (fn [i p] [p (str "/runtime/" i ".jar")]) jars)]
    (vec
     (concat
      ["/usr/bin/bwrap" "--unshare-all" "--unshare-user" "--disable-userns" "--die-with-parent"
       "--new-session" "--cap-drop" "ALL" "--clearenv"
       "--ro-bind" jre "/runtime/jre"
       "--ro-bind" bootstrap "/worker/bootstrap.clj"
       "--ro-bind" (str package-directory) "/package"
       "--proc" "/proc" "--dev" "/dev"
       "--size" "67108864" "--tmpfs" "/tmp"
       "--dir" "/work" "--chdir" "/work"
       "--setenv" "PATH" "/runtime/jre/bin" "--setenv" "LANG" "C.UTF-8"]
      (mapcat (fn [{:keys [source destination]}] ["--ro-bind" source destination]) libraries)
      (mapcat (fn [[source destination]] ["--ro-bind" source destination]) mounted-jars)
      ["--" "/runtime/jre/bin/java" "-Xmx192m" "-Xss512k" "-XX:+UseSerialGC"
       "-XX:ActiveProcessorCount=1" "-XX:MaxMetaspaceSize=128m"
       "-XX:ReservedCodeCacheSize=32m" "-XX:-UsePerfData"
       "-Djava.io.tmpdir=/tmp" "-Dclojure.main.report=stderr"
       "-cp" (str/join ":" (map second mounted-jars))
       "clojure.main" "/worker/bootstrap.clj"]))))

(defn- execute! [runtime package-directory request-id input {:keys [cancelled? deadline-ms]
                                                            :or {cancelled? (constantly false)}}]
  (let [limits (:limits runtime)
        payload (json/write-str (cond-> {:protocol 1 :request-id request-id :entry (:entry runtime)
                                        :input (schema/json-value input)
                                        :keyword-values (:keyword-values runtime)}
                                 (:check-source runtime) (assoc :check-source true)))
        _ (when (> (alength (files/utf8 payload)) (:worker-input-bytes limits))
            (failure :worker/input-limit))
        timeout-ms (min (:worker-timeout-ms limits)
                        (if deadline-ms (max 1 (- deadline-ms (System/currentTimeMillis))) Long/MAX_VALUE))
        unit (str "cordure-worker-" (UUID/randomUUID) ".service")
        result (process/run! {:argv (into (service-args unit limits timeout-ms)
                                          (sandbox-args runtime package-directory))
                              :input payload :environment (:environment runtime)
                              :timeout-ms (+ timeout-ms 1000) :output-bytes (:worker-output-bytes limits)
                              :cancelled? cancelled?
                              :stop! #(stop-service! unit (:environment runtime))})]
    (when-not (and (= :exited (:status result)) (zero? (or (:exit result) -1)))
      (failure (case (:status result) :timeout :worker/timeout :cancelled :worker/cancelled
                     :interrupted :worker/cancelled
                     :output-limit :worker/output-limit
                     (if (>= (:elapsed-ms result) timeout-ms) :worker/timeout :worker/exit))
               {:exit (:exit result) :elapsed-ms (:elapsed-ms result)
                :diagnostic (subs (:stderr result) 0 (min 2048 (count (:stderr result))))}))
    (let [response (try (schema/read-json (:stdout result))
                        (catch Exception _ (failure :worker/protocol)))]
      (when-not (and (map? response) (= 1 (:protocol response))
                     (= request-id (:request-id response))
                     (#{"ok" "error"} (:status response))
                     (= (set (keys response))
                        (if (= "ok" (:status response)) #{:protocol :request-id :status :value}
                            #{:protocol :request-id :status :error :diagnostic})))
        (failure :worker/protocol))
      (when (= "error" (:status response))
        (when-not (= "candidate-exception" (:error response)) (failure :worker/protocol))
        (try (schema/validate! contracts/worker-diagnostic-schema (:diagnostic response))
             (catch Exception _ (failure :worker/protocol)))
        (failure :worker/candidate-exception {:diagnostic (:diagnostic response)}))
      {:value (:value response) :elapsed-ms (:elapsed-ms result) :bytes (:bytes result) :unit unit})))

(defn check-source!
  "Load candidate source and resolve its entry in the ordinary isolated worker.
  No entry is invoked, package saved, evaluation issued, or host effect run."
  [runtime store source entry context]
  (when-not (:enabled? runtime) (failure :worker/unavailable))
  (when-not (#{"plugin/check" "plugin/invoke" "plugin/step"} entry)
    (failure :package/entry))
  (when-not (and (string? source) (<= (alength (files/utf8 source)) (:source-bytes contracts/limits)))
    (failure :package/source-size))
  (let [parent (files/mkdirs! (.resolve (:root store) "source-checks"))
        directory (Files/createTempDirectory parent "check-" (make-array FileAttribute 0))
        path (.resolve directory "plugin.clj")]
    (try
      (files/write-new! path source)
      (let [result (execute! (assoc runtime :entry entry :check-source true)
                             directory (:request/id context) nil context)]
        (when-not (= {:entry entry :loaded true} (:value result)) (failure :worker/protocol))
        {:status "checked" :entry entry :source-sha256 (files/sha256 source)
         :validation-level "isolated-load-only" :installation-eligible false})
      (finally
        (Files/deleteIfExists path)
        (Files/deleteIfExists directory)))))

(defn invoke! [runtime store package-id input context]
  (when-not (:enabled? runtime) (failure :worker/unavailable))
  (let [package (packages/verify! store package-id (:id runtime))
        manifest (:manifest package)
        contract (tasks/resolve! (:task-registry runtime) manifest)
        schemas (tasks/schemas (:task-registry runtime) contract (:capabilities manifest))]
    (schema/validate! (:worker-input schemas) input)
    (when (= "effect-tool" (:kind contract)) (effect-tool/input! contract input))
    (let [result (execute! (assoc runtime :keyword-values (:keyword-values contract) :entry (:entry contract))
                           (:directory package) (:request/id context) input context)]
      (schema/validate! (:worker-output schemas) (:value result))
      (when (= "effect-tool" (:kind contract)) (effect-tool/decision! contract (:value result)))
      result)))

(defn probe!
  "Verify the actual user-service cgroup controls before executing candidates.
  The trusted probe uses the same limits and launch path, outside the namespace,
  to read its own cgroup files. A sandbox smoke check follows in integration tests."
  [runtime]
  (let [unit (str "cordure-probe-" (UUID/randomUUID) ".service")
        expression
        "(require '[clojure.string :as s]) (let [read-text (fn [p] (java.nio.file.Files/readString (java.nio.file.Path/of p (make-array String 0)))) g (str \"/sys/fs/cgroup\" (last (s/split (s/trim (read-text \"/proc/self/cgroup\")) #\"::\")))] (prn (into {} (for [f [\"memory.max\" \"memory.swap.max\" \"pids.max\" \"cpu.max\"]] [f (s/trim (read-text (str g \"/\" f)))]))))"
        result (process/run! {:argv (into (service-args unit (:limits runtime) 10000)
                                          [(str (:jre runtime) "/bin/java") "-Xmx64m" "-XX:ActiveProcessorCount=1"
                                           "-cp" (str/join ":" (:jars runtime)) "clojure.main" "-e" expression])
                              :environment (:environment runtime) :timeout-ms 11000 :output-bytes 65536
                              :stop! #(stop-service! unit (:environment runtime))})
        observed (when (zero? (or (:exit result) -1))
                   (try (files/decode (str/trim (:stdout result))) (catch Exception _ nil)))
        expected {"memory.max" (str (get-in runtime [:limits :worker-memory-bytes]))
                  "memory.swap.max" "0" "pids.max" (str (get-in runtime [:limits :worker-tasks]))
                  "cpu.max" "100000 100000"}]
    (when-not (= expected observed)
      (failure :worker/resource-controls {:observed observed :exit (:exit result)
                                          :diagnostic (:stderr result)}))
    (assoc runtime :enabled? true :probe observed)))
