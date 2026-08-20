(ns ca.jhuo.cordure.sandbox
  "Restricted SCI evaluation. SCI is a language boundary; use worker-command for
   the separate-process resource boundary required for untrusted code."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [ca.jhuo.cordure.program :as program]
            [sci.core :as sci])
  (:import (java.io BufferedReader InputStreamReader OutputStreamWriter BufferedWriter)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent Executors TimeUnit TimeoutException Callable)))

(def allowed-symbols
  '[fn fn* let let* letfn if when when-not cond case do loop recur quote
    try catch finally throw and or -> ->> as-> some-> some->> for doseq
    alter-var-root -new-var
    + - * / = not < <= > >= inc dec
    assoc assoc-in dissoc update update-in get get-in contains?
    conj disj into merge select-keys keys vals
    vector hash-map sorted-map set list first second rest next nth count empty?
    map mapv filter remove reduce keep some every? identity constantly comp partial
    str name keyword symbol pr-str
    nil? boolean? string? keyword? symbol? number? map? vector? set? sequential?])

(defn options
  ([bindings] (options bindings nil))
  ([bindings runtime-artifact]
   {:deny '[eval load-string load-file slurp spit future pmap
            resolve requiring-resolve]
    :classes {}
    :namespaces (assoc (if runtime-artifact
                         (catalog-runtime/resolve-runtime-namespaces
                          runtime-artifact)
                         {})
                       'user
                       (into {} (map (fn [[k v]] [(symbol (name k)) v]))
                             bindings))}))

(defn eval-form
  ([form bindings] (eval-form form bindings 1000))
  ([form bindings timeout-ms]
   (eval-form form bindings timeout-ms nil))
  ([form bindings timeout-ms runtime-artifact]
   (program/assert-safe-form! form)
   (canonical/assert-edn! bindings :sandbox-bindings)
   (let [executor (Executors/newSingleThreadExecutor)
         task (.submit executor
                       ^Callable
                       (reify Callable
                         (call [_]
                           (sci/eval-string (pr-str form)
                                            (options bindings runtime-artifact)))))]
     (try
       (let [result (.get task timeout-ms TimeUnit/MILLISECONDS)]
         (when-not (or (ifn? result) (canonical/edn-value? result))
           (throw (ex-info "Sandbox produced a non-serializable value"
                           {:error/type :sandbox/non-edn-result})))
         result)
       (catch TimeoutException _
         (.cancel task true)
         (throw (ex-info "Sandbox evaluation timed out"
                         {:error/type :sandbox/timeout :timeout-ms timeout-ms})))
       (finally (.shutdownNow executor))))))

(defn invoke-pure
  ;; The timeout covers both compilation and invocation. This helper is for
  ;; trusted/local evaluation; untrusted Candidate calls must use an
  ;; IsolatedWorker so a timeout can terminate the entire process.
  ([form args timeout-ms]
   (invoke-pure form args timeout-ms nil))
  ([form args timeout-ms runtime-artifact]
   (program/assert-safe-form! form)
   (canonical/assert-edn! args :sandbox-args)
   (let [executor (Executors/newSingleThreadExecutor)
        task (.submit executor
                      ^Callable
                      (reify Callable
                        (call [_]
                          (let [f (sci/eval-string
                                   (pr-str form)
                                   (options {} runtime-artifact))]
                            (when-not (ifn? f)
                              (throw (ex-info "Sandbox form is not callable"
                                              {:error/type :sandbox/not-callable})))
                            (canonical/assert-edn! (apply f args)
                                                   :sandbox-result)))))]
    (try
      (.get task timeout-ms TimeUnit/MILLISECONDS)
      (catch TimeoutException _
        (.cancel task true)
        (throw (ex-info "Sandbox invocation timed out"
                        {:error/type :sandbox/timeout :timeout-ms timeout-ms})))
      (finally (.shutdownNow executor))))))

(defn invoke-artifact
  "Executes a content-verified function reference from a Build Artifact without
   installing it in a host Var."
  [build component-id args timeout-ms]
  (canonical/assert-content-id! :build :build/id build)
  (catalog-runtime/assert-build-runtime! build)
  (let [{:keys [artifact/hash entrypoint] :as artifact}
        (get-in build [:function-artifacts component-id])]
    (when-not artifact
      (throw (ex-info "Build Artifact has no component entrypoint"
                      {:error/type :build/entrypoint-missing
                       :component/id component-id})))
    (when-not (= hash (canonical/content-id :function entrypoint))
      (throw (ex-info "Build function Artifact hash mismatch"
                      {:error/type :build/function-hash-mismatch
                       :component/id component-id})))
    (invoke-pure entrypoint args timeout-ms (:catalog-runtime build))))

(defn worker-command
  "Data-only command for launching a separately constrained SCI worker.

   An OS/container launcher is a trusted descriptor with a :command-prefix and
   an :enforces set. Hard constraints are rejected unless the launcher attests
   that it enforces them; the library never silently treats JVM flags as an OS
   sandbox."
  [{:keys [java-command classpath memory-mb constraints launcher]}]
  (let [hard #{:cpu :filesystem :network :process-count}
        requested (set (for [[constraint value] constraints :when (some? value)]
                         constraint))
        missing (set/difference (set/intersection hard requested)
                                (set (:enforces launcher)))]
    (when (seq missing)
      (throw (ex-info "Worker launcher does not enforce requested constraints"
                      {:error/type :sandbox/unenforced-constraints
                       :missing missing})))
    (when-not (or (nil? launcher) (vector? (:command-prefix launcher)))
      (throw (ex-info "Sandbox launcher command must be a data vector"
                      {:error/type :sandbox/launcher-command})))
    (into (vec (:command-prefix launcher))
          [(or java-command "java")
           (str "-Xmx" (or memory-mb 128) "m")
           "-cp" classpath
           "clojure.main" "-m" "ca.jhuo.cordure.worker"])))

(defrecord IsolatedWorker [process writer reader lock max-output-bytes
                           require-attribution? constraints enforced-constraints
                           catalog-runtime])

(defn start-worker! [options]
  (let [runtime-artifact (:catalog-runtime options)
        _ (when runtime-artifact
            (catalog-runtime/assert-runtime-artifact! runtime-artifact))
        command (worker-command options)
        process (.start (ProcessBuilder. ^java.util.List command))]
    (->IsolatedWorker process
                      (BufferedWriter. (OutputStreamWriter. (.getOutputStream process)))
                      (BufferedReader. (InputStreamReader. (.getInputStream process)))
                      (Object.) (or (:max-output-bytes options) 1048576)
                      (true? (:require-attribution? options))
                      (:constraints options)
                      (get-in options [:launcher :enforces] #{})
                      runtime-artifact)))

(defn sandbox-contract [worker]
  {:constraints (:constraints worker)
   :enforced (:enforced-constraints worker)
   :memory-boundary :jvm-xmx
   :wall-clock-boundary :worker-process-termination
   :output-limit-bytes (:max-output-bytes worker)
   :attribution-required? (:require-attribution? worker)})

(defn- read-bounded-line [^BufferedReader reader max-bytes]
  (let [builder (StringBuilder.)]
    (loop []
      (let [value (.read reader)]
        (cond
          (= -1 value) (when (pos? (.length builder)) (.toString builder))
          (= (int \newline) value) (.toString builder)
          :else
          (do
            (.append builder (char value))
            ;; Character count is a safe lower bound for UTF-8 byte count and
            ;; prevents an unbounded allocation before the exact byte check.
            (when (> (.length builder) max-bytes)
              (throw (ex-info "Sandbox worker response exceeds its output limit"
                              {:error/type :sandbox/output-limit})))
            (recur)))))))

(defn eval-worker! [worker request]
  ;; Source forms commonly carry reader line/column metadata. It is not part of
  ;; the executable data contract, so remove it deterministically before the
  ;; strict worker boundary.
  (let [request (canonical/canonical-value request)
        configured (:catalog-runtime worker)
        supplied-runtime (:catalog-runtime request)]
    (when (and (contains? request :catalog-runtime)
               (not= supplied-runtime configured))
      (throw (ex-info "Candidate request cannot replace Worker Catalog Runtime"
                      {:error/type :sandbox/catalog-runtime-injection})))
    (when (and configured
               (contains? request :catalog-runtime/id)
               (not= (:catalog-runtime/id configured)
                     (:catalog-runtime/id request)))
      (throw (ex-info "Candidate request Catalog Runtime id mismatch"
                      {:error/type :sandbox/catalog-runtime-mismatch})))
    (let [request (cond-> (dissoc request :catalog-runtime/id)
                    configured (assoc :catalog-runtime configured))]
      (canonical/assert-edn! request :sandbox-worker-request)
      (when (and (:require-attribution? worker)
                 (not (every? #(contains? request %)
                              [:generation/id :run/id :grant/id])))
        (throw (ex-info "Sandbox request lacks runtime attribution"
                        {:error/type :sandbox/missing-attribution})))
      (let [worker-lock (:lock worker)]
    (locking worker-lock
      (let [executor (Executors/newSingleThreadExecutor)
            task (.submit
                  executor
                  ^Callable
                  (reify Callable
                    (call [_]
                      (.write ^BufferedWriter (:writer worker)
                              (str (pr-str request) "\n"))
                      (.flush ^BufferedWriter (:writer worker))
                      (read-bounded-line ^BufferedReader (:reader worker)
                                         (:max-output-bytes worker)))))
            transport-timeout (+ (long (or (:timeout-ms request) 1000))
                                 (long (or (:transport-grace-ms request) 10000)))]
        (try
          (if-let [line (.get task transport-timeout TimeUnit/MILLISECONDS)]
            (let [response
                  (do
              (when (> (alength (.getBytes ^String line StandardCharsets/UTF_8))
                       (:max-output-bytes worker))
                (throw (ex-info "Sandbox worker response exceeds its output limit"
                                {:error/type :sandbox/output-limit})))
              (edn/read-string line))]
              (when (= :sandbox/timeout (get-in response [:error :data :error/type]))
                ;; Interrupting a JVM thread is not a security boundary. Once
                ;; Candidate code exceeds its deadline this Worker is poisoned.
                (.destroyForcibly ^Process (:process worker)))
              response)
            (throw (ex-info "Sandbox worker exited without a response"
                            {:error/type :sandbox/worker-exited
                             :exit (when-not (.isAlive ^Process (:process worker))
                                     (.exitValue ^Process (:process worker)))})))
          (catch TimeoutException _
            (.cancel task true)
            (.destroyForcibly ^Process (:process worker))
            (throw (ex-info "Sandbox worker transport timed out"
                            {:error/type :sandbox/transport-timeout
                             :timeout-ms transport-timeout})))
          (catch clojure.lang.ExceptionInfo error
            (when (= :sandbox/output-limit (:error/type (ex-data error)))
              (.destroyForcibly ^Process (:process worker)))
            (throw error))
          (finally (.shutdownNow executor)))))))))

(defn stop-worker! [worker]
  (try (.close ^BufferedWriter (:writer worker)) (catch Exception _))
  (try (.close ^BufferedReader (:reader worker)) (catch Exception _))
  (when (.isAlive ^Process (:process worker))
    (.destroy ^Process (:process worker))
    (.waitFor ^Process (:process worker) 2 TimeUnit/SECONDS))
  {:status :stopped})
