(ns ca.jhuo.harness.mcp.stdio
  "Contained MCP child processes and bounded newline-delimited JSON-RPC."
  (:require [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jsonrpc :as wire]
            [ca.jhuo.harness.mcp.transport :as transport]
            [clojure.string :as str])
  (:import [java.lang ProcessHandle]
           [java.util UUID]
           [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(defn- kill! [^Process process]
  (with-open [children (.descendants (.toHandle process))]
    (doseq [child (reverse (.toList children))] (.destroyForcibly ^ProcessHandle child)))
  (.destroyForcibly process)
  (.waitFor process 2 TimeUnit/SECONDS))

(defn open! [config credential changed? notify! unit]
  (let [resolved (into {} (map (fn [[k env]] [k (transport/secret! credential env)]) (:env-refs config)))
        secrets (vec (vals resolved))
        child-env (merge {"PATH" "/usr/local/bin:/usr/bin:/bin" "LANG" "C.UTF-8"} resolved)
        launcher-env (merge (containment/launcher-environment) child-env)
        classpath (str/join java.io.File/pathSeparator
                           (map #(str (.toAbsolutePath (files/path %)))
                                (str/split (System/getProperty "java.class.path")
                                           (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))))
        prefix (containment/service-args unit {:memory-bytes 1073741824 :tasks 128 :cpu-percent 100
                                               :file-bytes 67108864 :open-files 256} nil)
        argv (vec (concat (butlast prefix) [(str "--working-directory=" (:directory config))]
                          (map #(str "--setenv=" %) (sort (keys child-env)))
                          ["--" (str (.resolve (files/path (System/getProperty "java.home")) "bin/java"))
                           "-Xmx128m" "-cp" classpath "clojure.main" "-m" "ca.jhuo.harness.service-launcher"
                           (str/join "," (sort (keys child-env)))] (:argv config)))
        builder (doto (ProcessBuilder. ^java.util.List argv)
                  (.directory (.toFile (files/path (:directory config)))))
        _ (.clear (.environment builder))
        _ (.putAll (.environment builder) launcher-env)
        process (.start builder)
        pending (atom {}) closed? (atom false)
        outgoing (ArrayBlockingQueue. 64)
        send! (fn [value]
                (when (or @closed? (not (.offer outgoing (wire/encode-frame value))))
                  (transport/fail! :mcp/disconnected)))
        disconnect! (fn []
                      (when (compare-and-set! closed? false true)
                        (doseq [[_ answer] @pending] (deliver answer {:disconnected true}))))]
    ;; Diagnostics are drained but are not persisted or exposed: child stderr can
    ;; contain credentials. Protocol results are redacted before leaving the client.
    (transport/daemon "mcp-stderr" #(try (with-open [in (.getErrorStream process)]
                                (let [bytes (byte-array 4096)] (while (pos? (.read in bytes)))))
                             (catch Exception _ nil)))
    (transport/daemon "mcp-writer"
            #(try
               (with-open [out (.getOutputStream process)]
                 (while (not @closed?)
                   (when-let [bytes (.poll outgoing 100 TimeUnit/MILLISECONDS)]
                     (.write out ^bytes bytes) (.flush out))))
               (catch Exception _ (disconnect!))))
    (transport/daemon "mcp-reader"
            #(try
               (with-open [in (.getInputStream process)]
                 (loop []
                   (when-not @closed?
                     (if-let [frame (wire/read-frame! in (:response-bytes config))]
                       (do
                         (when (:error frame) (transport/fail! :mcp/protocol))
                         (let [message (transport/redact (:value frame) secrets)]
                           (when-not (and (map? message) (= "2.0" (:jsonrpc message))) (transport/fail! :mcp/protocol))
                           (cond
                             (:method message)
                             (if (contains? message :id)
                               (send! (if (= "ping" (:method message))
                                        (wire/response (:id message) {})
                                        (wire/error-response (:id message) -32601 "Client capability is unavailable")))
                               (transport/notice! changed? message notify!))
                             (contains? message :id)
                             (when-let [answer (get @pending (:id message))] (deliver answer {:message message}))
                             :else (transport/fail! :mcp/protocol)))
                         (recur))
                       (disconnect!)))))
               (catch Exception _ (disconnect!))))
    {:alive? #(and (not @closed?) (.isAlive process))
     :notify! #(send! (wire/notification %1 %2))
     :request!
     (fn [method params supplied]
       (let [id (str (UUID/randomUUID)) answer (promise) ctx (transport/context config supplied)]
         (driver/check-context! ctx)
         (swap! pending (fn [entries]
                          (when (>= (count entries) 32) (transport/fail! :mcp/capacity))
                          (assoc entries id answer)))
         (try
           (send! {:jsonrpc "2.0" :id id :method method :params params})
           (loop []
             (driver/check-context! ctx)
             (let [value (deref answer 10 ::waiting)]
               (cond (= ::waiting value) (recur)
                     (:disconnected value) (transport/fail! :mcp/disconnected)
                     :else (transport/response! (:message value) id))))
           (catch Exception e
             (when (and (not= "initialize" method) (not (realized? answer)))
               (try (send! (wire/notification "notifications/cancelled" {:requestId id :reason "Request stopped"}))
                    (catch Exception _ nil)))
             (throw e))
           (finally (swap! pending dissoc id)))))
     :close!
     (fn []
       (disconnect!)
       (transport/daemon "mcp-close-input" #(try (.close (.getOutputStream process)) (catch Exception _ nil)))
       (when-not (.waitFor process 250 TimeUnit/MILLISECONDS) (kill! process))
       (containment/ensure-stopped! unit (containment/launcher-environment)))}))

