(ns ca.jhuo.harness.session-records-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.operations :as operations]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.session-records :as records]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files FileAlreadyExistsException LinkOption]
           [java.nio.file.attribute PosixFilePermission]))

(defn- open! [root identity calls]
  (files/mkdirs! root)
  (app/open!
   {:directory (str (.resolve root "store")) :workspace (str root) :model-build-id identity
    :model-plugin
    {:plugin/id :test/records :program seed/empty-program :handlers {}
     :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/records}}}}
     :adapters {:test/records (fn [{:keys [command]}]
                               (swap! calls conj command)
                               {:type :final :content (str "echo: " (:content (last (:messages command))))})}}}))

(defn- envelope [bundle]
  (let [payload (files/encode bundle)]
    {:format 1 :encoding "canonical-edn" :sha256 (files/sha256 payload) :payload payload}))

(deftest offline-export-and-cross-build-migration-keep-original-facts-and-do-not-run-queued-input
  (let [root (temp-dir) old-root (.resolve root "old") new-root (.resolve root "new")
        third-root (.resolve root "third") old-calls (atom []) new-calls (atom [])
        source (open! old-root "records-old-v1" old-calls) captured (atom nil)]
    (try
      (is (= :completed (:status (app/run-task! source "source" "remember token-137"))))
      (let [closed (store/events (:store source) "source") through (:event/seq (last closed))]
        (app/enqueue! source "source" "must not run during migration" {:input-id "queued" :mode :follow-up})
        (app/fork! source "source" "branch" through)
        (records/metadata! (:store source) "source" {:title "旧对话" :archived true})
        (is (= ["branch"] (mapv :session/id (:sessions (records/list-sessions (:store source) {})))))
        (let [page (records/list-sessions (:store source) {:include-archived true :limit 1})
              second-page (records/list-sessions (:store source) {:include-archived true :after (:next-cursor page)})]
          (is (= ["branch"] (mapv :session/id (:sessions page))))
          (is (= "旧对话" (:title (first (:sessions second-page)))))
          (is (:archived (first (:sessions second-page)))))
        (let [facts (store/events (:store source) "source") exported (records/export-session (:store source) "source")
              file (.resolve root "conversation.edn")
              first-page (records/events-page (:store source) "source" 0 2)
              remaining (records/events-page (:store source) "source" (:next-cursor first-page) 100)]
          (is (= facts (into (:events first-page) (:events remaining))))
          (is (nil? (:next-cursor remaining)))
          (is (= "source" (:session/id (records/export-file! (:store source) "source" file))))
          (is (= #{PosixFilePermission/OWNER_READ PosixFilePermission/OWNER_WRITE}
                 (Files/getPosixFilePermissions file (make-array LinkOption 0))))
          (is (= exported (records/read-archive-file file)))
          (let [size (alength (files/utf8 (files/encode exported)))
                bounded (.resolve root "bounded.edn")]
            (with-redefs [records/max-archive-file-bytes (dec size)]
              (is (= :session/archive-size
                     (:error/type (error-data #(records/export-file! (:store source) "source" bounded)))))
              (is (not (Files/exists bounded (make-array LinkOption 0)))))
            (with-redefs [records/max-archive-file-bytes size]
              (is (= size (:bytes (records/export-file! (:store source) "source" bounded))))
              (is (= exported (records/read-archive-file bounded)))))
          (is (thrown? FileAlreadyExistsException (records/export-file! (:store source) "source" file)))
          (is (= facts (store/events (:store source) "source")))
          (reset! captured {:closed closed :facts facts :through through :exported exported
                            :host-build-id (:host-build-id source)})))
      (finally (app/close! source)))
    (with-open [s (store/open! (.resolve old-root "store"))]
      (is (= (:exported @captured) (records/export-session s "source")))
      (is (= 1 (count @old-calls))))
    (let [target (open! new-root "records-new-v2" new-calls)]
      (try
        (let [{:keys [exported closed through host-build-id]} @captured
              imported (records/import-session! (:store target) "migrated" exported nil)
              state (app/session-state target "migrated")
              bundle (records/inspect-archive exported)]
          (is (not= host-build-id (:host-build-id target)))
          (is (= through (:source/seq imported)))
          (is (= [host-build-id] (:source/host-build-ids imported)))
          (is (= (:messages (agent/replay nil closed)) (:messages state)))
          (is (empty? (:inbox state)))
          (is (nil? (:pending state)))
          (is (nil? (:revision state)))
          (is (= [:session/imported] (mapv :event/type (store/events (:store target) "migrated"))))
          (is (= (:facts @captured) (get-in bundle [:archives (:root bundle) :events])))
          (is (empty? @new-calls))
          (is (= imported (records/import-session! (:store target) "migrated" exported nil)))
          (is (= :completed (:status (app/run-task! target "migrated" "next task")))))
        (let [reexport (records/export-session (:store target) "migrated")
              bundle (records/inspect-archive reexport)
              original (records/inspect-archive (:exported @captured))
              third (open! third-root "records-third-v3" (atom []))]
          (is (= 2 (count (:archives bundle))))
          (is (= (get-in original [:archives (:root original)]) (get-in bundle [:archives (:root original)])))
          (try
            (records/import-session! (:store third) "twice-migrated" reexport nil)
            (is (= (:messages (app/session-state target "migrated"))
                   (:messages (app/session-state third "twice-migrated"))))
            (let [again (records/inspect-archive (records/export-session (:store third) "twice-migrated"))]
              (is (= 3 (count (:archives again))))
              (is (= (:archives bundle) (select-keys (:archives again) (keys (:archives bundle))))))
            (finally (app/close! third))))
        (is (= 1 (count @new-calls)))
        (finally (app/close! target))))))

(deftest archives-reject-corruption-incompatible-facts-and-invalid-boundaries-before-writing
  (let [root (temp-dir) host (open! root "records-corruption-v1" (atom []))]
    (try
      (app/run-task! host "source" "hello")
      (let [s (:store host) exported (records/export-session s "source")
            bundle (records/inspect-archive exported) source-archive (get-in bundle [:archives (:root bundle)])
            broken (update source-archive :events
                           (fn [events] (mapv #(cond-> % (= :turn/start (:event/type %)) (assoc :revision 999)) events)))
            broken-id (files/digest broken)
            before (store/query s "SELECT key,data FROM meta ORDER BY key" [])]
        (is (= :session/archive-digest
               (:error/type (error-data #(records/import-session! s "bad" (assoc exported :sha256 "bad") nil)))))
        (is (= :session/archive-identity
               (:error/type (error-data #(records/import-session! s "bad"
                                                                 (envelope (assoc bundle :root broken-id :archives {broken-id broken})) nil)))))
        (is (= :session/fork-boundary
               (:error/type (error-data #(records/import-session! s "bad" exported 1)))))
        (is (= :session/exists
               (:error/type (error-data #(records/import-session! s "source" exported nil)))))
        (let [payload (str (:payload exported) " nil")]
          (is (= :session/archive-format
                 (:error/type (error-data #(records/import-session! s "bad"
                                                                   (assoc exported :payload payload :sha256 (files/sha256 payload)) nil))))))
        (is (empty? (store/events s "bad")))
        (is (= before (store/query s "SELECT key,data FROM meta ORDER BY key" [])))
        (is (= :session/not-found (:error/type (error-data #(records/session s "missing" false)))))
        (is (= :session/page-limit (:error/type (error-data #(records/events-page s "source" 0 0)))))
        (is (= :session/metadata (:error/type (error-data #(records/metadata! s "source" {:archived "false"}))))))
      (finally (app/close! host)))))

(deftest record-views-read-legacy-stores-without-migration-and-coexist-with-the-owner
  (let [base (temp-dir) directory (.resolve base "legacy store λ")]
    (with-open [s (store/open! directory)]
      (store/append-event! s "s" {:event/id "legacy-fork" :event/type :session/forked :session/id "s"
                                   :source/session "parent" :source/seq 1 :source/digest "historical-digest" :messages []})
      (store/execute! s "DROP TABLE operations" [])
      (store/execute! s "DROP TABLE session_metadata" []))
    (let [before (files/sha256-file (.resolve directory "harness.sqlite"))]
      (with-open [s (store/open-records! directory)]
        (is (= ["s"] (mapv :session/id (:sessions (records/list-sessions s {})))))
        (is (empty? (operations/list-operations s nil 10)))
        (is (nil? (operations/get-operation s "missing")))
        (is (= 1 (count (:archives (records/inspect-archive (records/export-session s "s"))))))
        (is (not (store/table-exists? s "operations")))
        (is (not (store/table-exists? s "session_metadata")))
        (is (= :store/read-only (:error/type (error-data #(store/set-meta! s "forbidden" 1))))))
      (is (= before (files/sha256-file (.resolve directory "harness.sqlite")))))
    (with-open [owner (store/open! directory) reader (store/open-records! directory)]
      (store/append-event! owner "s" {:event/id "pause" :event/type :session/paused :paused? true})
      (is (= true (:paused? (records/session reader "s" false))))
      (is (= :store/locked (:error/type (error-data #(store/open! directory))))))))
