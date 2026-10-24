(ns ca.jhuo.harness.process
  "Bounded external process execution; argv is never interpreted by a shell."
  (:refer-clojure :exclude [run!])
  (:require [ca.jhuo.harness.files :as files])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.lang ProcessHandle]
           [java.util.concurrent TimeUnit]))

(defn- daemon [f]
  (doto (Thread. ^Runnable f) (.setDaemon true) (.start)))

(defn- drain [^InputStream stream total max-bytes exceeded]
  (let [answer (promise)]
    (daemon
     (fn []
       (with-open [in stream out (ByteArrayOutputStream.)]
         (try
           (let [buffer (byte-array 4096)]
             (loop []
               (let [n (.read in buffer)]
                 (when (pos? n)
                   (let [after (swap! total + n)
                         keep (max 0 (min n (- max-bytes (- after n))))]
                     (when (pos? keep) (.write out buffer 0 (int keep)))
                     (when (> after max-bytes) (reset! exceeded true)))
                   (recur)))))
           (catch Exception _ nil)
           (finally (deliver answer (.toString out "UTF-8")))))))
    answer))

(defn- terminate! [^Process process stop!]
  ;; Clear interruption while reaping the process group, then restore it for
  ;; the caller. An exception in a cancellation callback must not leak a child.
  (let [interrupted (atom (Thread/interrupted))]
    (try
      (when stop! (try (stop!) (catch Exception _ nil)))
      (with-open [children (.descendants (.toHandle process))]
        (doseq [child (reverse (.toList children))]
          (.destroyForcibly ^ProcessHandle child)))
      (.destroyForcibly process)
      (try (.waitFor process 5 TimeUnit/SECONDS)
           (catch InterruptedException _ (reset! interrupted true)))
      (finally (when @interrupted (.interrupt (Thread/currentThread)))))))

(defn run!
  "Run one argv with a wall deadline and bounded stdout+stderr. stop! must kill
  the external containment group as well when a launcher owns the actual child."
  [{:keys [argv input timeout-ms output-bytes cancelled? stop! directory environment]
    :or {input "" timeout-ms 15000 output-bytes 1048576 cancelled? (constantly false)}}]
  (let [builder (ProcessBuilder. ^java.util.List (mapv str argv))
        _ (when directory (.directory builder (.toFile (files/path directory))))
        _ (when environment
            (.clear (.environment builder))
            (.putAll (.environment builder) environment))
        process (.start builder)
        started (System/nanoTime)
        total (atom 0) exceeded (atom false)
        stdout (drain (.getInputStream process) total output-bytes exceeded)
        stderr (drain (.getErrorStream process) total output-bytes exceeded)
        stopped (atom false)
        stop-process! #(when (compare-and-set! stopped false true) (terminate! process stop!))]
    (daemon #(try
               (with-open [out (.getOutputStream process)] (.write out (files/utf8 input)))
               (catch Exception _ nil)))
    (try
      (let [reason
            (loop []
              (cond
                @exceeded :output-limit
                (cancelled?) :cancelled
                (>= (/ (- (System/nanoTime) started) 1000000) timeout-ms) :timeout
                (.waitFor process 10 TimeUnit/MILLISECONDS) :exited
                :else (recur)))]
        (when-not (= :exited reason) (stop-process!))
        (let [out (deref stdout 2000 "") err (deref stderr 2000 "")]
          {:status (if @exceeded :output-limit reason)
           :exit (when-not (.isAlive process) (.exitValue process))
           :stdout out :stderr err :bytes @total
           :elapsed-ms (long (/ (- (System/nanoTime) started) 1000000))}))
      (catch InterruptedException _
        (stop-process!)
        (.interrupt (Thread/currentThread))
        {:status :interrupted :stdout "" :stderr "" :bytes @total
         :exit (when-not (.isAlive process) (.exitValue process))
         :elapsed-ms (long (/ (- (System/nanoTime) started) 1000000))})
      (catch Throwable e (stop-process!) (throw e))
      (finally (when (.isAlive process) (stop-process!))))))
