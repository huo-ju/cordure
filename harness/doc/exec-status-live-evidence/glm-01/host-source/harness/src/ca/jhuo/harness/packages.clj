(ns ca.jhuo.harness.packages
  "Persist source packages without loading candidate code into the host."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.store :as store])
  (:import [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute]))

(defn directory [store package-id]
  (when-not (and (string? package-id) (re-matches #"pkg-[0-9a-f]{64}" package-id))
    (throw (ex-info "Invalid package id" {:error/type :package/id})))
  (.resolve (.resolve (:root store) "packages") package-id))

(defn verify!
  "Verify exact immutable bytes and runtime compatibility before use."
  [store package-id worker-runtime-id]
  (let [record (or (store/record store :packages package-id)
                   (throw (ex-info "Package does not exist" {:error/type :package/missing})))
        dir (directory store package-id)
        _ (when (Files/isSymbolicLink dir)
            (throw (ex-info "Artifact directory cannot be a symlink" {:error/type :package/corrupt})))
        source (files/read-bounded (.resolve dir "plugin.clj") (:source-bytes contracts/limits))
        manifest-text (files/read-bounded (.resolve dir "package.edn") (:package-record-bytes contracts/limits))]
    (when (Files/isSymbolicLink dir)
      (throw (ex-info "Artifact directory cannot be a symlink" {:error/type :package/corrupt})))
    (when-not (and (= contracts/format-version (:format record))
                   (= worker-runtime-id (:worker-runtime-id record)))
      (throw (ex-info "Package runtime is incompatible" {:error/type :package/incompatible})))
    (contracts/validate-manifest! (:manifest record))
    (when-not (and (= (files/encode record) manifest-text)
                   (= (:source-sha256 record) (files/sha256-file (.resolve dir "plugin.clj"))))
      (throw (ex-info "Package bytes do not match the stored manifest"
                      {:error/type :package/corrupt :package-id package-id})))
    (assoc record :source source :directory (str dir))))

(defn save!
  "The command ID assigns a stable package ID. Retrying cannot create a second
  package or replace the bytes of an existing one. No candidate code executes."
  [{:keys [mutex] :as store} worker-runtime-id command-id manifest source]
  (contracts/validate-manifest! manifest)
  (when-not (and (string? source) (<= (alength (files/utf8 source)) (:source-bytes contracts/limits)))
    (throw (ex-info "Candidate source exceeds limit" {:error/type :package/source-size})))
  (let [manifest (into {} (map (fn [[k v]] [(keyword k) v])) (schema/json-value manifest))
        package-id (str "pkg-" (files/sha256 command-id))
        record {:format 1 :package-id package-id :manifest manifest
                :source-sha256 (files/sha256 source) :worker-runtime-id worker-runtime-id
                :created-command command-id}
        record-text (files/encode record)
        _ (when (> (alength (files/utf8 record-text)) (:package-record-bytes contracts/limits))
            (throw (ex-info "Package manifest and examples exceed limit" {:error/type :package/manifest-size})))
        parent (files/mkdirs! (.resolve (:root store) "packages"))
        destination (directory store package-id)]
    (locking mutex
      (if (Files/exists destination (make-array LinkOption 0))
        (let [existing (files/decode (files/read-bounded (.resolve destination "package.edn")
                                                       (:package-record-bytes contracts/limits)))]
          (when-not (and (= record existing)
                         (= source (files/read-bounded (.resolve destination "plugin.clj")
                                                      (:source-bytes contracts/limits))))
            (throw (ex-info "Package command reused with different content"
                            {:error/type :package/immutable-conflict}))))
        (let [temporary (Files/createTempDirectory parent ".saving-" (make-array FileAttribute 0))]
          (files/write-new! (.resolve temporary "plugin.clj") source)
          (files/write-new! (.resolve temporary "package.edn") record-text)
          (files/sync-directory! temporary)
          (files/publish-directory! temporary destination)))
      (store/put-record! store :packages package-id record))
    record))
