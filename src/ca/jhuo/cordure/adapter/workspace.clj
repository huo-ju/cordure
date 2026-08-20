(ns ca.jhuo.cordure.adapter.workspace
  "COW workspace adapter backed by immutable Root manifests."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.root :as root]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import (java.io FileOutputStream OutputStreamWriter)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)))

(defn- head-file [directory workspace]
  (io/file directory (str (canonical/sha256 workspace) ".head.edn")))

(defn- operation-file [directory intent]
  (when directory
    (io/file directory "operations"
             (str (canonical/sha256 (:idempotency-key intent)) ".edn"))))

(defn- atomic-write-edn! [destination value]
  (when destination
    (let [parent (.getParentFile ^java.io.File destination)
          _ (.mkdirs parent)
          temporary (io/file parent
                             (str "." (.getName ^java.io.File destination)
                                  ".tmp-" (System/nanoTime)))]
      (with-open [stream (FileOutputStream. temporary)
                  writer (OutputStreamWriter. stream StandardCharsets/UTF_8)]
        (.write writer (pr-str value))
        (.flush writer)
        (.sync (.getFD stream)))
      (Files/move (.toPath temporary) (.toPath ^java.io.File destination)
                  (into-array StandardCopyOption
                              [StandardCopyOption/ATOMIC_MOVE
                               StandardCopyOption/REPLACE_EXISTING]))))
  value)

(defn- read-operation [directory intent]
  (when-let [file (operation-file directory intent)]
    (when (.exists file) (edn/read-string (slurp file)))))

(defn- publish-head! [directory workspace root-id]
  (when directory
    (let [directory (io/file directory)
          _ (.mkdirs directory)
          destination (head-file directory workspace)
          manifest {:workspace workspace :root/id root-id}]
      (atomic-write-edn! destination manifest)))
  root-id)

(defn- persisted-head [directory workspace]
  (when directory
    (let [file (head-file directory workspace)]
      (when (.exists file)
        (:root/id (edn/read-string (slurp file)))))))

(defn- externalize-value [blob-store value]
  (if (and blob-store
           (or (instance? (Class/forName "[B") value)
               (and (string? value)
                    (> (alength (.getBytes ^String value "UTF-8")) 1024))))
    {:type :blob :hash (root/put-blob! blob-store value)}
    value))

(defn- materialize-value [blob-store value]
  (if (and blob-store (= :blob (:type value)) (:hash value))
    (root/get-blob blob-store (:hash value))
    value))

(defrecord WorkspaceAdapter [store blob-store heads receipts head-directory]
  adapter/BoundaryAdapter
  (execute! [this intent]
    (or (get @receipts (:idempotency-key intent))
        (when (read-operation head-directory intent)
          (let [outcome (adapter/reconcile! this intent)]
            (if (= :applied (:reconciliation/status outcome))
              (:receipt outcome)
              (throw (ex-info "Workspace operation marker conflicts with current head"
                              {:error/type :workspace/reconciliation-conflict
                               :intent/id (:intent/id intent)})))))
        (let [{:keys [workspace path value]} (:payload intent)
              previous-id (or (get @heads workspace)
                              (persisted-head head-directory workspace))
              previous (when previous-id (root/get-root store previous-id))
              current (or (:root/content previous) {})
              next-content (case (:operation intent)
                             :workspace/write (assoc-in current path
                                                        (externalize-value blob-store value))
                             :workspace/delete (update-in current (butlast path)
                                                          dissoc (last path))
                             :workspace/read current
                             (throw (ex-info "Unsupported workspace operation"
                                             {:error/type :workspace/operation})))
              next-root (root/make-root :workspace :workspace/v1 next-content
                                        (cond-> [] previous-id (conj previous-id)))
              _ (root/put-root! store next-root)
              receipt (canonical/with-content-id
                       :receipt :receipt/id
                       {:result/version adapter/adapter-result-version
                        :result/type :execute
                        :subject/id (adapter/intent-subject-id intent)
                        :intent/id (:intent/id intent)
                        :operation/id (:operation/id intent)
                        :status :succeeded
                        :external-ref (:root/id next-root)
                        :result (if (= :workspace/read (:operation intent))
                                  (materialize-value blob-store (get-in current path))
                                  {:root/id (:root/id next-root)})
                        :recovery-token
                        (when (and previous-id
                                   (not= :workspace/read (:operation intent)))
                          {:recovery/id (canonical/content-id :recovery intent)
                           :recovery/type :restore-root
                           :adapter :workspace
                           :handler :workspace/restore-root
                           :handler/version 1
                           :catalog/id (:catalog/id intent)
                           :workspace workspace
                           :previous-root previous-id
                           :candidate-root (:root/id next-root)
                           :fence (:fence intent)})})
              marker {:marker/version 1 :status :prepared
                      :intent/id (:intent/id intent)
                      :operation/id (:operation/id intent)
                      :workspace workspace :previous-root previous-id
                      :candidate-root (:root/id next-root) :receipt receipt}
              _ (atomic-write-edn! (operation-file head-directory intent) marker)
              _ (when-not (= :workspace/read (:operation intent))
                  (publish-head! head-directory workspace (:root/id next-root)))
              _ (when-not (= :workspace/read (:operation intent))
                  (swap! heads assoc workspace (:root/id next-root)))
              _ (atomic-write-edn! (operation-file head-directory intent)
                                   (assoc marker :status :applied))]
          (swap! receipts assoc (:idempotency-key intent) receipt)
          receipt)))
  (reconcile! [_ intent]
    (if-let [receipt (get @receipts (:idempotency-key intent))]
      (adapter/reconciliation-outcome intent :applied receipt)
      (or
        (when-let [{:keys [workspace previous-root candidate-root receipt]
                    :as marker}
                   (read-operation head-directory intent)]
          (let [current (persisted-head head-directory workspace)]
            (cond
              (= current candidate-root)
              (do
                (atomic-write-edn! (operation-file head-directory intent)
                                   (assoc marker :status :applied))
                (swap! heads assoc workspace candidate-root)
                (swap! receipts assoc (:idempotency-key intent) receipt)
                (adapter/reconciliation-outcome intent :applied receipt))

              (= current previous-root)
              (do
                (publish-head! head-directory workspace candidate-root)
                (atomic-write-edn! (operation-file head-directory intent)
                                   (assoc marker :status :applied))
                (swap! heads assoc workspace candidate-root)
                (swap! receipts assoc (:idempotency-key intent) receipt)
                (adapter/reconciliation-outcome intent :applied receipt))

              :else (adapter/reconciliation-outcome
                     intent :conflict
                     {:workspace workspace
                      :expected #{previous-root candidate-root}
                      :actual current}))))
        ;; This Adapter writes the operation marker before publishing the Head.
        ;; Therefore absence of a marker in a durable head-directory proves
        ;; that the effect did not start and is safe to retry.
        (if head-directory
          (adapter/reconciliation-outcome
           intent :not-executed {:operation-marker :absent})
          (adapter/reconciliation-outcome intent :unknown)))))
  (recover! [_ token]
    (when-not (and (= :workspace/restore-root (:handler token))
                   (= 1 (:handler/version token)))
      (throw (ex-info "Unsupported pinned Workspace recovery handler"
                      {:error/type :recovery/handler-version
                       :handler (:handler token) :version (:handler/version token)})))
    (let [workspace (:workspace token)
          current (or (get @heads workspace)
                      (persisted-head head-directory workspace))]
      (cond
        (= current (:previous-root token))
        (adapter/recovery-outcome token :already-recovered)

        (= current (:candidate-root token))
        (do (publish-head! head-directory workspace (:previous-root token))
            (swap! heads assoc workspace (:previous-root token))
            (adapter/recovery-outcome token :recovered))

        :else
        (adapter/recovery-outcome token :conflict
                                  {:expected (:candidate-root token)
                                   :actual current}))))
  (inspect! [_ external-ref]
    (if-let [value (root/get-root store external-ref)]
      (adapter/inspection-outcome external-ref :present value)
      (adapter/inspection-outcome external-ref :absent)))
  adapter/ObservationalEquivalence
  (observation-contract [_]
    {:contract/id :workspace/content-v1
     :lease-keys [:share-key :contract-hash]
     :require-healthy? true})
  (equivalent? [_ lease-a lease-b contract]
    (and (adapter/contract-equivalent? lease-a lease-b contract)
         (= (:root/content (root/get-root store (:external-ref lease-a)))
            (:root/content (root/get-root store (:external-ref lease-b)))))))

(defn workspace-adapter
  ([] (workspace-adapter (root/memory-root-store) (root/memory-blob-store)))
  ([store] (workspace-adapter store (root/memory-blob-store)))
  ([store blob-store] (workspace-adapter store blob-store nil))
  ([store blob-store head-directory]
   (->WorkspaceAdapter store blob-store (atom {}) (atom {}) head-directory)))

(defn initialize-workspace! [adapter workspace content]
  (let [workspace-root (root/make-root :workspace :workspace/v1 content)]
    (root/put-root! (:store adapter) workspace-root)
    (publish-head! (:head-directory adapter) workspace (:root/id workspace-root))
    (swap! (:heads adapter) assoc workspace (:root/id workspace-root))
    (:root/id workspace-root)))

(defn workspace-root [adapter workspace]
  (or (get @(:heads adapter) workspace)
      (persisted-head (:head-directory adapter) workspace)))
