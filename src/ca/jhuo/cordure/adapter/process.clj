(ns ca.jhuo.cordure.adapter.process
  "Managed OS process acquisition with stable operation ids and terminate tokens."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import (java.io FileOutputStream OutputStreamWriter)
           (java.lang ProcessBuilder ProcessHandle)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.util.concurrent TimeUnit)))

(defn- process-start-instant [process-handle]
  (let [value (.startInstant (.info ^ProcessHandle process-handle))]
    (when (.isPresent value) (str (.get value)))))

(defn- process-identity [^Process process operation-id]
  {:pid (.pid process)
   :start-instant (process-start-instant (.toHandle process))
   :operation/id operation-id})

(defn- marker-file [directory intent]
  (when directory
    (io/file directory (str (canonical/sha256 (:idempotency-key intent)) ".edn"))))

(defn- persist-marker! [directory intent receipt]
  (when-let [destination (marker-file directory intent)]
    (let [parent (.getParentFile destination)
          _ (.mkdirs parent)
          temporary (io/file parent (str "." (.getName destination) ".tmp-"
                                          (System/nanoTime)))]
      (with-open [stream (FileOutputStream. temporary)
                  writer (OutputStreamWriter. stream StandardCharsets/UTF_8)]
        (.write writer (pr-str {:marker/version 1 :status :started
                                :idempotency-key (:idempotency-key intent)
                                :receipt receipt}))
        (.flush writer)
        (.sync (.getFD stream)))
      (Files/move (.toPath temporary) (.toPath destination)
                  (into-array StandardCopyOption
                              [StandardCopyOption/ATOMIC_MOVE
                               StandardCopyOption/REPLACE_EXISTING]))))
  receipt)

(defn- read-marker [directory intent]
  (when-let [file (marker-file directory intent)]
    (when (.exists file) (edn/read-string (slurp file)))))

(defrecord ProcessAdapter [handles receipts marker-directory]
  adapter/BoundaryAdapter
  (execute! [_ intent]
    (or (get @receipts (:idempotency-key intent))
        (case (:operation intent)
          :process/start
          (let [{:keys [command directory environment]} (:payload intent)
                builder (ProcessBuilder. ^java.util.List (mapv str command))
                _ (when directory (.directory builder (java.io.File. ^String directory)))
                _ (when environment (.putAll (.environment builder) environment))
                process (.start builder)
                external-ref (str "process:" (:operation/id intent))
                identity (process-identity process (:operation/id intent))
                _ (checkpoint/reached! :process/started
                                       {:intent/id (:intent/id intent)
                                        :pid (:pid identity)
                                        :process/identity identity})
                receipt (canonical/with-content-id
                         :receipt :receipt/id
                         {:intent/id (:intent/id intent)
                         :operation/id (:operation/id intent)
                         :status :succeeded
                         :external-ref external-ref
                         :result {:pid (:pid identity)
                                  :process/identity identity}
                         :recovery-token
                         {:recovery/id (canonical/content-id :recovery intent)
                          :recovery/type :release
                          :adapter :process
                          :handler :process/terminate
                          :handler/version 1
                          :catalog/id (:catalog/id intent)
                          :payload {:external-ref external-ref
                                    :process/identity identity}
                          :fence (:fence intent)}})]
            (swap! handles assoc external-ref process)
            (swap! receipts assoc (:idempotency-key intent) receipt)
            (persist-marker! marker-directory intent receipt)
            (checkpoint/reached! :process/marker-persisted
                                 {:intent/id (:intent/id intent)
                                  :receipt/id (:receipt/id receipt)
                                  :process/identity identity})
            receipt)
          (throw (ex-info "Unsupported process operation"
                          {:error/type :process/operation})))) )
  (reconcile! [_ intent]
    (or (get @receipts (:idempotency-key intent))
        (:receipt (read-marker marker-directory intent))
        (let [external-ref (str "process:" (:operation/id intent))]
          (when-let [process (get @handles external-ref)]
            (canonical/with-content-id
             :receipt :receipt/id
             {:intent/id (:intent/id intent)
             :operation/id (:operation/id intent)
             :status :succeeded :external-ref external-ref
             :result {:pid (.pid ^Process process)
                      :process/identity
                      (process-identity process (:operation/id intent))}
             :recovery-token {:recovery/id (canonical/content-id :recovery intent)
                              :recovery/type :release :adapter :process
                              :handler :process/terminate :handler/version 1
                              :catalog/id (:catalog/id intent)
                              :payload {:external-ref external-ref
                                        :process/identity
                                        (process-identity process (:operation/id intent))}
                              :fence (:fence intent)}})))))
  (recover! [_ token]
    (when-not (and (= :process/terminate (:handler token))
                   (= 1 (:handler/version token)))
      (throw (ex-info "Unsupported pinned Process recovery handler"
                      {:error/type :recovery/handler-version
                       :handler (:handler token) :version (:handler/version token)})))
    (let [external-ref (get-in token [:payload :external-ref])
          expected (get-in token [:payload :process/identity])]
      (if-let [process (get @handles external-ref)]
        (do
          (when (.isAlive ^Process process)
            (.destroy ^Process process)
            (when-not (.waitFor ^Process process 2 java.util.concurrent.TimeUnit/SECONDS)
              (.destroyForcibly ^Process process)))
          (swap! handles dissoc external-ref)
          {:status :recovered :external-ref external-ref})
        (let [pid (:pid expected)
              optional (when pid (ProcessHandle/of (long pid)))
              process-handle (when (and optional (.isPresent optional))
                               (.get optional))
              observed (when process-handle
                         (process-start-instant process-handle))]
          (cond
            (nil? process-handle)
            {:status :already-recovered :external-ref external-ref}

            (or (nil? (:start-instant expected))
                (not= (:start-instant expected) observed))
            {:status :conflict :reason :pid-reused :external-ref external-ref
             :expected expected :observed {:pid pid :start-instant observed}}

            :else
            (do
              (.destroy ^ProcessHandle process-handle)
              (try (.get (.onExit ^ProcessHandle process-handle) 2 TimeUnit/SECONDS)
                   (catch Exception _ (.destroyForcibly ^ProcessHandle process-handle)))
              {:status :recovered :external-ref external-ref
               :process/identity expected}))))))
  (inspect! [_ external-ref]
    (when-let [process (get @handles external-ref)]
      {:external-ref external-ref :pid (.pid ^Process process)
       :alive? (.isAlive ^Process process)}))
  adapter/ObservationalEquivalence
  (observation-contract [_]
    {:contract/id :process/identity-v1
     :lease-keys [:external-ref :contract-hash :fence]
     :require-healthy? true})
  (equivalent? [_ lease-a lease-b contract]
    (and (adapter/contract-equivalent? lease-a lease-b contract)
         (let [a (get @handles (:external-ref lease-a))
               b (get @handles (:external-ref lease-b))]
           (and a b (.isAlive ^Process a) (.isAlive ^Process b)
                (= (.pid ^Process a) (.pid ^Process b)))))))

(defn process-adapter
  ([] (process-adapter nil))
  ([marker-directory]
   (when marker-directory (.mkdirs (io/file marker-directory)))
   (->ProcessAdapter (atom {}) (atom {}) marker-directory)))
