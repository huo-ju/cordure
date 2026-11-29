(ns ca.jhuo.harness.store
  "One local SQLite store, held exclusively by one host process."
  (:require [ca.jhuo.harness.files :as files])
  (:import [java.io Closeable]
           [java.nio.channels FileChannel OverlappingFileLockException]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.sql Connection DriverManager]
           [java.util UUID]))

(defrecord Store [root ^Connection db channel file-lock mutex]
  Closeable
  (close [_]
    (locking mutex
      (try (.close db)
           (finally (.release ^java.nio.channels.FileLock file-lock)
                    (.close ^FileChannel channel))))))

(defrecord RecordView [root ^Connection db mutex read-only?]
  Closeable
  (close [_] (locking mutex (.close db))))

(defn execute! [{:keys [^Connection db mutex read-only?]} sql parameters]
  (when read-only? (throw (ex-info "Record views cannot write" {:error/type :store/read-only})))
  (locking mutex
    (with-open [s (.prepareStatement db sql)]
      (doseq [[i v] (map-indexed vector parameters)] (.setObject s (inc i) v))
      (.executeUpdate s))))

(defn query [{:keys [^Connection db mutex]} sql parameters]
  (locking mutex
    (with-open [s (.prepareStatement db sql)]
      (doseq [[i v] (map-indexed vector parameters)] (.setObject s (inc i) v))
      (with-open [rs (.executeQuery s)]
        (let [metadata (.getMetaData rs)
              columns (mapv (fn [i] [i (keyword (.getColumnLabel metadata i))])
                            (range 1 (inc (.getColumnCount metadata))))]
          (loop [rows []]
            (if (.next rs)
              (recur (conj rows (into {} (map (fn [[i k]] [k (.getObject rs (int i))])) columns)))
              rows)))))))

(defn table-exists? [s table]
  (boolean (seq (query s "SELECT name FROM sqlite_master WHERE type='table' AND name=?" [table]))))

(defn open-records!
  "Read an existing v1 database without creating directories, host locks or tables.
  SQLite supplies a consistent read snapshot even while an execution host owns it."
  [directory]
  (let [root (.toAbsolutePath (files/path directory))
        path (.resolve root "harness.sqlite")]
    (when-not (Files/isRegularFile path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
      (throw (ex-info "Store does not exist" {:error/type :store/missing})))
    (Class/forName "org.sqlite.JDBC")
    (let [db (DriverManager/getConnection (str "jdbc:sqlite:" (.toUri path) "?mode=ro"))
          view (->RecordView root db (Object.) true)]
      (try
        (with-open [statement (.createStatement db)]
          (.execute statement "PRAGMA query_only=ON")
          (.execute statement "PRAGMA busy_timeout=5000"))
        (when-not (= 1 (:user_version (first (query view "PRAGMA user_version" []))))
          (throw (ex-info "Unsupported store format" {:error/type :store/version})))
        view
        (catch Throwable e (.close db) (throw e))))))

(defn transaction!
  "Hold the store mutex and commit all SQL effects together. Nested operations
  join the enclosing transaction. Never wait for model/worker I/O in f."
  [{:keys [^Connection db mutex] :as store} f]
  (locking mutex
    (if-not (.getAutoCommit db)
      (f store)
      (do
        (.setAutoCommit db false)
        (try
          (let [result (f store)] (.commit db) result)
          (catch Throwable e (.rollback db) (throw e))
          (finally (.setAutoCommit db true)))))))

(def ^:private ddl
  ["CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, data TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS packages (id TEXT PRIMARY KEY, data TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS evaluations (id TEXT PRIMARY KEY, data TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS installations (revision INTEGER PRIMARY KEY, bundle_id TEXT UNIQUE NOT NULL, data TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS events (session_id TEXT NOT NULL, seq INTEGER NOT NULL, event_id TEXT UNIQUE NOT NULL, data TEXT NOT NULL, PRIMARY KEY(session_id,seq))"
   "CREATE TABLE IF NOT EXISTS commands (id TEXT PRIMARY KEY, session_id TEXT NOT NULL, status TEXT NOT NULL, attempt INTEGER NOT NULL, data TEXT NOT NULL, result TEXT)"
   "CREATE TABLE IF NOT EXISTS continuations (id TEXT PRIMARY KEY, session_id TEXT NOT NULL, status TEXT NOT NULL, data TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS operations (id TEXT PRIMARY KEY, session_id TEXT NOT NULL, status TEXT NOT NULL, data TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS session_metadata (session_id TEXT PRIMARY KEY, title TEXT, archived INTEGER NOT NULL DEFAULT 0)"
   "CREATE INDEX IF NOT EXISTS operations_session ON operations(session_id,status)"
   "CREATE INDEX IF NOT EXISTS commands_session ON commands(session_id,status)"
   "CREATE INDEX IF NOT EXISTS continuations_session ON continuations(session_id,status)"])

(defn open! [directory]
  (let [root (files/mkdirs! directory)
        db-path (.resolve root "harness.sqlite")
        _ (when-not (Files/exists db-path (make-array LinkOption 0))
            (Files/createFile db-path (into-array FileAttribute
                                                   [(PosixFilePermissions/asFileAttribute
                                                     (PosixFilePermissions/fromString "rw-------"))])))
        channel (FileChannel/open (.resolve root "host.lock")
                                  (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))
        file-lock (try (.tryLock channel)
                       (catch OverlappingFileLockException _ nil))]
    (when-not file-lock
      (.close channel)
      (throw (ex-info "Store is already owned by a host" {:error/type :store/locked})))
    (try
      (Class/forName "org.sqlite.JDBC")
      (let [db (DriverManager/getConnection (str "jdbc:sqlite:" (.resolve root "harness.sqlite")))
            store (->Store root db channel file-lock (Object.))]
        (try
          (with-open [s (.createStatement db)]
            (.execute s "PRAGMA busy_timeout=5000")
            (.execute s "PRAGMA journal_mode=WAL")
            (.execute s "PRAGMA synchronous=FULL")
            (.execute s "PRAGMA foreign_keys=ON"))
          (let [version (:user_version (first (query store "PRAGMA user_version" [])))
                tables (query store "SELECT name FROM sqlite_master WHERE type='table'" [])]
            (when-not (or (= 1 version) (and (zero? version) (empty? tables)))
              (throw (ex-info "Unsupported store format" {:error/type :store/version :version version}))))
          (transaction! store (fn [s]
                                (doseq [sql ddl] (execute! s sql []))
                                (execute! s "INSERT INTO meta(key,data) VALUES ('store/id',?) ON CONFLICT(key) DO NOTHING"
                                          [(files/encode (str (UUID/randomUUID)))])
                                (execute! s "PRAGMA user_version=1" [])))
          store
          (catch Throwable e (.close db) (throw e))))
      (catch Throwable e
        (.release file-lock) (.close channel) (throw e)))))

(defn- table-name [table]
  (case table :packages "packages" :evaluations "evaluations"
        (throw (ex-info "Unknown immutable record table" {:error/type :store/table}))))

(defn record [store table id]
  (some-> (first (query store (str "SELECT data FROM " (table-name table) " WHERE id=?") [id]))
          :data files/decode))

(defn records [store table]
  (mapv (comp files/decode :data)
        (query store (str "SELECT data FROM " (table-name table) " ORDER BY rowid") [])))

(defn put-record! [store table id value]
  (transaction!
   store
   (fn [s]
     (if-let [existing (record s table id)]
       (do (when-not (= value existing)
             (throw (ex-info "Immutable record already exists"
                             {:error/type :store/immutable-conflict :id id}))) existing)
       (do (execute! s (str "INSERT INTO " (table-name table) " (id,data) VALUES (?,?)")
                     [id (files/encode value)]) value)))))

(defn meta-value [store key]
  (some-> (first (query store "SELECT data FROM meta WHERE key=?" [key])) :data files/decode))

(defn id
  "Opaque identity for this database in its canonical data directory. Reopening
  or using a path alias preserves it; copying the database to another directory
  does not. A legacy read-only view has no identity until opened for execution."
  [store]
  (when-let [nonce (meta-value store "store/id")]
    (when-not (and (string? nonce)
                   (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" nonce))
      (throw (ex-info "Invalid persisted store identity" {:error/type :store/identity})))
    (str "store-" (files/digest [nonce (str (.toRealPath (:root store) (make-array LinkOption 0)))]))))

(defn set-meta! [store key value]
  (execute! store "INSERT INTO meta(key,data) VALUES (?,?) ON CONFLICT(key) DO UPDATE SET data=excluded.data"
            [key (files/encode value)]) value)

(defn events [store session-id]
  (mapv (comp files/decode :data)
        (query store "SELECT data FROM events WHERE session_id=? ORDER BY seq" [session-id])))

(defn events-since
  "Read every fact after the exclusive cursor, without a UI pagination limit."
  [store session-id after]
  (mapv (comp files/decode :data)
        (query store "SELECT data FROM events WHERE session_id=? AND seq>? ORDER BY seq"
               [session-id after])))

(defn event [store session-id event-id]
  (some-> (first (query store "SELECT data FROM events WHERE session_id=? AND event_id=?" [session-id event-id]))
          :data files/decode))

(defn append-event!
  "An event ID is idempotent only for identical facts. Assign seq transactionally."
  [store session-id event]
  (transaction!
   store
   (fn [s]
     (when-not (string? (:event/id event))
       (throw (ex-info "Persisted event needs a stable id" {:error/type :store/event-id})))
     (if-let [row (first (query s "SELECT session_id,data FROM events WHERE event_id=?" [(:event/id event)]))]
       (let [old (files/decode (:data row))]
         (when-not (and (= session-id (:session_id row))
                        (= (dissoc old :event/seq :event/format) (dissoc event :event/seq :event/format)))
           (throw (ex-info "Event identity reused for different facts"
                           {:error/type :store/event-conflict :event/id (:event/id event)})))
         old)
       (let [seq-no (inc (long (or (:n (first (query s "SELECT MAX(seq) AS n FROM events WHERE session_id=?"
                                                    [session-id]))) 0)))
             value (assoc event :event/seq seq-no :event/format 1)]
         (execute! s "INSERT INTO events(session_id,seq,event_id,data) VALUES (?,?,?,?)"
                   [session-id seq-no (:event/id value) (files/encode value)]) value)))))

(defn command [store id]
  (when-let [r (first (query store "SELECT * FROM commands WHERE id=?" [id]))]
    {:command (files/decode (:data r)) :status (keyword (:status r)) :session-id (:session_id r)
     :attempt (:attempt r) :result (some-> (:result r) files/decode)}))

(defn request-command! [store session-id event]
  (transaction!
   store
   (fn [s]
     (let [c (:command event) old (command s (:command/id c))]
       (when (and old (not= session-id (:session-id old)))
         (throw (ex-info "Command belongs to another session" {:error/type :command/session})))
       (when (and (nil? old) (not= 1 (:attempt c)))
         (throw (ex-info "First command attempt must be one" {:error/type :command/attempt})))
       (when (= :settled (:status old))
         (throw (ex-info "Settled command cannot execute again" {:error/type :command/already-settled})))
       (when (and old (not= :interrupted (:status old)))
         (throw (ex-info "Command already in flight" {:error/type :command/in-flight})))
       (when (and old (not= (inc (:attempt old)) (:attempt c)))
         (throw (ex-info "Unexpected retry attempt" {:error/type :command/attempt})))
       (execute! s "INSERT INTO commands(id,session_id,status,attempt,data) VALUES (?,?,'running',?,?) ON CONFLICT(id) DO UPDATE SET status='running',attempt=excluded.attempt,data=excluded.data,result=NULL"
                 [(:command/id c) session-id (:attempt c) (files/encode c)])
       (append-event! s session-id event)))))

(defn settle-command! [store session-id event]
  (transaction!
   store
   (fn [s]
     (let [old (command s (:command/id event))]
       (when-not (and old (= session-id (:session-id old)) (#{:running :settled} (:status old))
                      (= (:attempt event) (:attempt old))
                      (= (:request/id event) (get-in old [:command :request/id])))
         (throw (ex-info "Result does not match the recorded attempt"
                         {:error/type :command/stale-result})))
       (if (= :settled (:status old))
         (do
           (when-not (= (dissoc (:result old) :event/seq :event/format)
                        (dissoc event :event/seq :event/format))
             (throw (ex-info "Command has another result" {:error/type :command/result-conflict})))
           (:result old))
         (let [fact (append-event! s session-id event)]
           (execute! s "UPDATE commands SET status='settled',result=? WHERE id=?"
                     [(files/encode fact) (:command/id event)]) fact))))))

(defn record-event! [store session-id event]
  (case (:event/type event)
    (:model/requested :tool/requested :effect/requested) (request-command! store session-id event)
    (:model/result :model/failed :tool/result :tool/failed :effect/result :effect/failed) (settle-command! store session-id event)
    (append-event! store session-id event)))

(defn interrupt-commands! [store session-id]
  (transaction!
   store
   (fn [s]
     (mapv
      (fn [row]
        (let [c (files/decode (:data row))
              event (cond-> {:event/id (str (:request/id c) "/interrupted")
                             :event/type :command/interrupted :command/id (:command/id c)
                             :request/id (:request/id c) :attempt (:attempt c)}
                      (:parent-command/id c) (assoc :event/type :effect/interrupted
                                                    :parent-command/id (:parent-command/id c)))]
          (execute! s "UPDATE commands SET status='interrupted' WHERE id=?" [(:command/id c)])
          (append-event! s session-id event)))
      (query s "SELECT data FROM commands WHERE session_id=? AND status='running' ORDER BY rowid"
             [session-id])))))

(defn installation [store revision]
  (some-> (first (query store "SELECT data FROM installations WHERE revision=?" [revision]))
          :data files/decode))
(defn active-installation [store]
  (some-> (first (query store "SELECT data FROM installations ORDER BY revision DESC LIMIT 1" []))
          :data files/decode))
(defn insert-installation! [store value]
  (execute! store "INSERT INTO installations(revision,bundle_id,data) VALUES (?,?,?)"
            [(:revision value) (:bundle-id value) (files/encode value)]) value)

(defn continuation [store id]
  (some-> (first (query store "SELECT data FROM continuations WHERE id=?" [id])) :data files/decode))
(defn continuations [store session-id]
  (mapv (comp files/decode :data)
        (query store "SELECT data FROM continuations WHERE session_id=? ORDER BY rowid" [session-id])))
(defn put-continuation! [store value]
  (execute! store "INSERT INTO continuations(id,session_id,status,data) VALUES (?,?,?,?) ON CONFLICT(id) DO UPDATE SET status=excluded.status,data=excluded.data"
            [(:id value) (:session-id value) (name (:status value)) (files/encode value)]) value)
