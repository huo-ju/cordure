(ns ca.jhuo.cordure.adapter.process
  "Managed OS process acquisition with stable operation ids and terminate tokens."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [clojure.java.io :as io])
  (:import (java.io FileOutputStream)
           (java.lang ProcessBuilder ProcessHandle)
           (java.nio.file Files StandardCopyOption)
           (java.util.concurrent TimeUnit)))

(defn- process-start-instant [process-handle]
  (let [value (.startInstant (.info ^ProcessHandle process-handle))]
    (when (.isPresent value) (str (.get value)))))

(defn- process-subject [intent]
  (select-keys intent adapter/intent-subject-fields))

(defn- process-external-ref [intent]
  (canonical/content-id :process-external (process-subject intent)))

(defn- process-identity [^Process process intent]
  {:pid (.pid process)
   :start-instant (process-start-instant (.toHandle process))
   :operation/id (:operation/id intent)
   :intent/id (:intent/id intent)
   :effect/owner (:effect/owner intent)
   :subject/id (canonical/content-id :process-subject
                                     (process-subject intent))})

(defn- live-identity [^Process process expected]
  (assoc expected :pid (.pid process)
         :start-instant (process-start-instant (.toHandle process))))

(defn- same-live-process? [^Process process expected]
  (= (select-keys expected [:pid :start-instant])
     (select-keys (live-identity process expected) [:pid :start-instant])))

(defn- marker-file [directory intent]
  (when directory
    (io/file directory (str (canonical/sha256 (process-subject intent)) ".edn"))))

(defn- persist-marker! [directory intent receipt]
  (when-let [destination (marker-file directory intent)]
    (let [parent (.getParentFile destination)
          _ (.mkdirs parent)
          temporary (io/file parent (str "." (.getName destination) ".tmp-"
                                          (System/nanoTime)))]
      (with-open [stream (FileOutputStream. temporary)]
        (.write stream
                (canonical/canonical-bytes
                 {:marker/version 2 :status :started
                  :process/subject (process-subject intent)
                  :intent/subject-id (adapter/intent-subject-id intent)
                  :receipt receipt}))
        (.flush stream)
        (.sync (.getFD stream)))
      (Files/move (.toPath temporary) (.toPath destination)
                  (into-array StandardCopyOption
                              [StandardCopyOption/ATOMIC_MOVE
                               StandardCopyOption/REPLACE_EXISTING]))))
  receipt)

(declare verified-marker-file)

(defn- read-marker [directory intent]
  (when-let [file (marker-file directory intent)]
    (when (.exists file) (verified-marker-file file intent))))

(defn- verified-marker-file
  ([file] (verified-marker-file file nil))
  ([file intent]
  (try
    (let [marker (canonical/read-canonical-bytes
                  (Files/readAllBytes (.toPath ^java.io.File file))
                  :process-marker)
          receipt (:receipt marker)
          subject (:process/subject marker)
          identity (get-in receipt [:result :process/identity])
          external-ref (:external-ref receipt)]
      (canonical/assert-strict-edn! marker :process-marker)
      (when-not (and (= 2 (:marker/version marker))
                     (= :started (:status marker))
                     (map? receipt)
                     (= (:intent/subject-id marker) (:subject/id receipt))
                     (= (:subject/id identity)
                        (canonical/content-id :process-subject subject))
                     (= external-ref
                        (canonical/content-id :process-external subject))
                     (= identity
                        (get-in receipt [:recovery-token :payload
                                         :process/identity]))
                     (or (nil? intent)
                         (and (= subject (process-subject intent))
                              (= (:intent/subject-id marker)
                                 (adapter/intent-subject-id intent))
                              (= external-ref (process-external-ref intent)))))
        (throw (ex-info "Malformed Process marker"
                        {:error/type :process/marker-grammar})))
      (canonical/assert-content-id! :receipt :receipt/id receipt)
      marker)
    (catch Exception _ nil))))

(defn- markers-for-external-ref [directory external-ref]
  (when directory
    (vec
     (keep (fn [file]
             (when (and (.isFile ^java.io.File file)
                        (.endsWith (.getName ^java.io.File file) ".edn"))
               (let [marker (verified-marker-file file)]
                 (when (= external-ref (get-in marker [:receipt :external-ref]))
                   marker))))
           (seq (.listFiles (io/file directory)))))))

(defn- stale-markers-for-intent [directory intent]
  (when directory
    (vec
     (keep (fn [file]
             (when (and (.isFile ^java.io.File file)
                        (.endsWith (.getName ^java.io.File file) ".edn"))
               (let [marker (verified-marker-file file)
                     subject (:process/subject marker)]
                 (when (and marker
                            (= (:idempotency-key intent)
                               (:idempotency-key subject))
                            (= (:intent/id intent) (:intent/id subject))
                            (= (:operation/id intent) (:operation/id subject))
                            (not= (process-subject intent) subject))
                   marker))))
           (seq (.listFiles (io/file directory)))))))

(defrecord ProcessAdapter [handles receipts recovered marker-directory]
  adapter/BoundaryAdapter
  (execute! [_ intent]
    (or (get @receipts (adapter/intent-subject-id intent))
        (case (:operation intent)
          :process/start
          (let [{:keys [command directory environment]} (:payload intent)
                builder (ProcessBuilder. ^java.util.List (mapv str command))
                _ (when directory (.directory builder (java.io.File. ^String directory)))
                _ (when environment (.putAll (.environment builder) environment))
                process (.start builder)
                external-ref (process-external-ref intent)
                identity (process-identity process intent)
                _ (checkpoint/reached! :process/started
                                       {:intent/id (:intent/id intent)
                                        :pid (:pid identity)
                                        :process/identity identity})
                receipt (canonical/with-content-id
                         :receipt :receipt/id
                         {:result/version adapter/adapter-result-version
                          :result/type :execute
                          :subject/id (adapter/intent-subject-id intent)
                          :intent/id (:intent/id intent)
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
            (swap! handles assoc external-ref
                   {:process process :process/identity identity})
            (swap! receipts assoc (adapter/intent-subject-id intent) receipt)
            (swap! recovered disj external-ref)
            (persist-marker! marker-directory intent receipt)
            (checkpoint/reached! :process/marker-persisted
                                 {:intent/id (:intent/id intent)
                                  :receipt/id (:receipt/id receipt)
                                  :process/identity identity})
            receipt)
          (throw (ex-info "Unsupported process operation"
                          {:error/type :process/operation})))) )
  (reconcile! [_ intent]
    (let [receipt
          (or (get @receipts (adapter/intent-subject-id intent))
              (:receipt (read-marker marker-directory intent))
              (let [external-ref (process-external-ref intent)]
                (when-let [{:keys [process process/identity]}
                           (get @handles external-ref)]
                  (canonical/with-content-id
                   :receipt :receipt/id
                   {:result/version adapter/adapter-result-version
                    :result/type :execute
                    :subject/id (adapter/intent-subject-id intent)
                    :intent/id (:intent/id intent)
                    :operation/id (:operation/id intent)
                    :status :succeeded :external-ref external-ref
                    :result {:pid (.pid ^Process process)
                             :process/identity identity}
                    :recovery-token
                    {:recovery/id (canonical/content-id :recovery intent)
                     :recovery/type :release :adapter :process
                     :handler :process/terminate :handler/version 1
                     :catalog/id (:catalog/id intent)
                     :payload {:external-ref external-ref
                               :process/identity identity}
                    :fence (:fence intent)}}))))
          stale (stale-markers-for-intent marker-directory intent)]
      (cond
        receipt
        (adapter/reconciliation-outcome intent :applied receipt)
        (seq stale)
        (adapter/reconciliation-outcome
         intent :conflict
         {:reason :stale-process-subject
          :marker-subjects (mapv :intent/subject-id stale)})
        :else
        (adapter/reconciliation-outcome intent :unknown))))
  (recover! [_ token]
    (when-not (and (= :process/terminate (:handler token))
                   (= 1 (:handler/version token)))
      (throw (ex-info "Unsupported pinned Process recovery handler"
                      {:error/type :recovery/handler-version
                       :handler (:handler token) :version (:handler/version token)})))
    (let [external-ref (get-in token [:payload :external-ref])
          expected (get-in token [:payload :process/identity])]
      (if-let [{:keys [process process/identity]} (get @handles external-ref)]
        (if-not (and (= identity expected)
                     (same-live-process? process expected))
          (adapter/recovery-outcome
           token :conflict
           {:reason :process-subject-mismatch :external-ref external-ref
            :expected expected :observed (live-identity process identity)})
          (do
            (when (.isAlive ^Process process)
              (.destroy ^Process process)
              (when-not (.waitFor ^Process process 2 java.util.concurrent.TimeUnit/SECONDS)
                (.destroyForcibly ^Process process)))
            (swap! handles dissoc external-ref)
            (swap! recovered conj external-ref)
            (adapter/recovery-outcome token :recovered)))
        (let [pid (:pid expected)
              optional (when pid (ProcessHandle/of (long pid)))
              process-handle (when (and optional (.isPresent optional))
                               (.get optional))
              observed (when process-handle
                         (process-start-instant process-handle))]
          (cond
            (nil? process-handle)
            (do (swap! recovered conj external-ref)
                (adapter/recovery-outcome token :already-recovered))

            (or (nil? (:start-instant expected))
                (not= (:start-instant expected) observed))
            (adapter/recovery-outcome
             token :conflict
             {:reason :pid-reused :external-ref external-ref
              :expected expected :observed {:pid pid :start-instant observed}})

            :else
            (do
              (.destroy ^ProcessHandle process-handle)
              (try (.get (.onExit ^ProcessHandle process-handle) 2 TimeUnit/SECONDS)
                   (catch Exception _ (.destroyForcibly ^ProcessHandle process-handle)))
              (swap! recovered conj external-ref)
              (adapter/recovery-outcome token :recovered)))))))
  (inspect! [_ external-ref]
    (if-let [{:keys [process process/identity]} (get @handles external-ref)]
      (if-not (.isAlive ^Process process)
        (adapter/inspection-outcome external-ref :absent)
        (if (same-live-process? process identity)
          (adapter/inspection-outcome
           external-ref :present
           {:external-ref external-ref :pid (.pid ^Process process)
            :alive? true :process/identity identity})
          (adapter/inspection-outcome
           external-ref :conflict
           {:reason :process-subject-mismatch :expected identity
            :observed (live-identity process identity)})))
      (if (contains? @recovered external-ref)
        (adapter/inspection-outcome external-ref :absent)
        (let [markers (markers-for-external-ref marker-directory external-ref)]
          (if (= 1 (count markers))
        (let [marker (first markers)
              expected (or (get-in marker [:receipt :result :process/identity])
                           (get-in marker [:receipt :recovery-token :payload
                                           :process/identity]))
              pid (:pid expected)
              optional (when pid (ProcessHandle/of (long pid)))
              handle (when (and optional (.isPresent optional)) (.get optional))
              observed (when handle (process-start-instant handle))]
          (cond
            (nil? handle)
            (adapter/inspection-outcome external-ref :absent)

            (or (nil? (:start-instant expected))
                (not= (:start-instant expected) observed))
            (adapter/inspection-outcome
             external-ref :conflict
             {:reason :pid-reused :expected expected
              :observed {:pid pid :start-instant observed}})

            (not (.isAlive ^ProcessHandle handle))
            (adapter/inspection-outcome external-ref :absent)

            :else
            (adapter/inspection-outcome
             external-ref :present
             {:external-ref external-ref :pid pid :alive? true
              :process/identity expected})))
          (adapter/inspection-outcome
           external-ref (if (seq markers) :conflict :unknown)
           {:reason (if (seq markers)
                      :ambiguous-durable-identity
                      :durable-identity-unavailable)}))))))
  adapter/ObservationalEquivalence
  (observation-contract [_]
    {:contract/id :process/identity-v1
     :lease-keys [:external-ref :contract-hash :fence]
     :require-healthy? true})
  (equivalent? [_ lease-a lease-b contract]
    (and (adapter/contract-equivalent? lease-a lease-b contract)
         (let [a (:process (get @handles (:external-ref lease-a)))
               b (:process (get @handles (:external-ref lease-b)))]
           (and a b (.isAlive ^Process a) (.isAlive ^Process b)
                (= (.pid ^Process a) (.pid ^Process b)))))))

(defn process-adapter
  ([] (process-adapter nil))
  ([marker-directory]
   (when marker-directory (.mkdirs (io/file marker-directory)))
   (->ProcessAdapter (atom {}) (atom {}) (atom #{}) marker-directory)))
