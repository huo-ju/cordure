(ns ca.jhuo.harness.session-records
  "Offline session browsing and provenance-preserving conversation migration."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.sessions :as sessions]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.text-page :as text-page]
            [clojure.edn :as edn])
  (:import [java.io PushbackReader StringReader]
           [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.file Files OpenOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(def max-archive-bytes 134217728)
(def max-archive-file-bytes (* 2 max-archive-bytes))
(defn- fail! [code] (throw (ex-info "Session records operation failed" {:error/type code})))
(defn- archive-key [digest] (str "session/archive/" digest))
(defn- exists! [s id]
  (sessions/valid-id! id)
  (when-not (seq (store/query s "SELECT 1 AS present FROM events WHERE session_id=? LIMIT 1" [id]))
    (fail! :session/not-found))
  id)
(defn- limit! [n maximum]
  (when-not (and (integer? n) (<= 1 n maximum)) (fail! :session/page-limit)) n)

(defn list-sessions
  [s {:keys [after limit include-archived] :or {after "" limit 50 include-archived false}}]
  (when-not (and (string? after) (<= (count after) 512) (boolean? include-archived))
    (fail! :session/query))
  (limit! limit 200)
  (let [metadata? (store/table-exists? s "session_metadata")
        rows (if metadata?
               (store/query s (str "SELECT e.session_id,COUNT(*) AS events,m.title,COALESCE(m.archived,0) AS archived "
                                    "FROM events e LEFT JOIN session_metadata m ON e.session_id=m.session_id "
                                    "WHERE e.session_id>? AND (?=1 OR COALESCE(m.archived,0)=0) "
                                    "GROUP BY e.session_id ORDER BY e.session_id LIMIT ?")
                            [after (if include-archived 1 0) (inc limit)])
               (store/query s (str "SELECT session_id,COUNT(*) AS events,NULL AS title,0 AS archived FROM events "
                                    "WHERE session_id>? GROUP BY session_id ORDER BY session_id LIMIT ?") [after (inc limit)]))
        selected (vec (take limit rows))]
    {:sessions (mapv #(hash-map :session/id (:session_id %) :events (:events %)
                                :title (:title %) :archived (not (zero? (long (:archived %))))) selected)
     :next-cursor (when (> (count rows) limit) (:session_id (last selected)))}))

(defn metadata! [s id changes]
  (when-not (and (map? changes) (seq changes) (every? #{:title :archived} (keys changes))
                 (or (not (contains? changes :title))
                     (and (string? (:title changes)) (<= (count (:title changes)) 256)))
                 (or (not (contains? changes :archived)) (boolean? (:archived changes))))
    (fail! :session/metadata))
  (store/transaction!
   s (fn [s]
       (exists! s id)
       (let [old (first (store/query s "SELECT title,archived FROM session_metadata WHERE session_id=?" [id]))
             value (merge {:title (:title old) :archived (= 1 (:archived old))} changes)]
         (store/execute! s "INSERT INTO session_metadata(session_id,title,archived) VALUES (?,?,?) ON CONFLICT(session_id) DO UPDATE SET title=excluded.title,archived=excluded.archived"
                         [id (:title value) (if (:archived value) 1 0)])
         (assoc value :session/id id)))))

(defn session [s id include-messages]
  (when-not (boolean? include-messages) (fail! :session/query))
  (store/transaction!
   s (fn [s]
       (exists! s id)
       (let [state (agent/replay (store/events s id))
             value (select-keys state [:phase :event/seq :paused? :task/id :turn/id :last-status :last-reason
                                      :last-reply :inbox :model-requests :candidate-count :fork :import])]
         (cond-> (assoc value :session/id id)
           include-messages (assoc :messages (:messages state) :context/summary (:context/summary state)))))))

(defn events-page [s id after limit]
  (exists! s id)
  (when-not (and (integer? after) (<= 0 after Long/MAX_VALUE)) (fail! :session/query))
  (limit! limit 1000)
  (let [rows (store/query s "SELECT data FROM events WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?"
                         [id after (inc limit)])
        events (mapv (comp files/decode :data) (take limit rows))]
    {:session/id id :events events :next-cursor (when (> (count rows) limit) (:event/seq (last events)))}))

(defn- preview [content]
  (let [^String text (if (string? content) content (files/encode content))
        ;; At most 16 KiB of UTF-8, with complete Unicode code points.
        end (.offsetByCodePoints text 0 (min 4096 (.codePointCount text 0 (.length text))))]
    {:text (subs text 0 end) :truncated? (< end (.length text))}))

(defn transcript
  "A bounded display page from one consistent fact projection. Message indices
  remain stable as facts append; export retains the original unabridged content."
  [s id before limit]
  (limit! limit 100)
  (store/transaction!
   s (fn [s]
       (exists! s id)
       (let [state (agent/replay (store/events s id))
             messages (:messages state) total (count messages)
             end (if (nil? before) total before)]
         (when-not (and (integer? end) (<= 0 end total)) (fail! :session/message-cursor))
         (let [start (max 0 (- end limit))]
           {:session/id id :event/seq (:event/seq state) :total total
            :metadata (let [row (when (store/table-exists? s "session_metadata")
                                  (first (store/query s "SELECT title,archived FROM session_metadata WHERE session_id=?" [id])))]
                        {:title (:title row) :archived (= 1 (:archived row))})
            :model-request/id (when (= :model/request (get-in state [:pending :command/type]))
                                (get-in state [:pending :request/id]))
            :next-before (when (pos? start) start)
            :state (select-keys state [:phase :paused? :task/id :turn/id :last-status :last-reason
                                      :model-requests :candidate-count])
            :pending (mapv (fn [input] (merge (select-keys input [:input/id :mode]) (preview (:content input))))
                           (:inbox state))
            :entries (mapv (fn [index]
                             (let [message (nth messages index)]
                               (cond-> (merge {:index index} (select-keys message [:role :tool :call/id])
                                              (preview (or (:content message) "")))
                                 (seq (:tool-calls message)) (assoc :tools (mapv :tool (:tool-calls message))))))
                           (range start end))})))))

(defn message-content
  "Read one immutable message's text or serialized tool calls without exporting
  an entire conversation. Each continuation can pin the original text digest."
  [s id index part offset limit sha256]
  (when-not (and (integer? index) (<= 0 index Integer/MAX_VALUE) (#{"content" "tool-calls"} part))
    (fail! :session/message-query))
  (store/transaction!
   s (fn [s]
       (exists! s id)
       (let [messages (:messages (agent/replay (store/events s id)))
             message (or (get messages index) (fail! :session/message-cursor))
             content (if (= part "tool-calls") (or (:tool-calls message) []) (or (:content message) ""))
             text (if (string? content) content (files/encode content))]
         (merge {:session/id id :index index :part part}
                (text-page/page text offset limit sha256))))))

(defn- references [archive]
  (keep #(when (= :session/imported (:event/type %)) (:source/archive %)) (:events archive)))

(defn- reachable [root archives]
  (loop [pending [root] visited #{}]
    (if-let [id (peek pending)]
      (if (contains? visited id)
        (recur (pop pending) visited)
        (let [archive (get archives id)]
          (when-not archive (fail! :session/archive-origin))
          (recur (into (pop pending) (references archive)) (conj visited id))))
      visited)))

(defn export-session
  "An EDN payload keeps keyword/numeric identities intact across JSON transport.
  Referenced imported archives are flattened, so repeated migration is lossless."
  [s id]
  (store/transaction!
   s (fn [s]
       (exists! s id)
       (let [archive {:format 1 :session/id id :events (store/events s id)
                      :continuations (store/continuations s id)
                      :installations (mapv #(select-keys (files/decode (:data %))
                                                        [:revision :bundle-id :host-build-id :worker-runtime-id])
                                            (store/query s "SELECT data FROM installations ORDER BY revision" []))}
             root (files/digest archive)
             archives
             (loop [pending (vec (references archive)) archives {root archive}]
               (if-let [digest (peek pending)]
                 (if (contains? archives digest)
                   (recur (pop pending) archives)
                   (let [source (store/meta-value s (archive-key digest))]
                     (when-not (and source (= digest (files/digest source))) (fail! :session/archive-origin))
                     (recur (into (pop pending) (references source)) (assoc archives digest source))))
                 archives))
             payload (files/encode {:format 1 :kind "harness-session-bundle" :root root :archives archives})]
         (when (> (alength (files/utf8 payload)) max-archive-bytes) (fail! :session/archive-size))
         {:format 1 :encoding "canonical-edn" :sha256 (files/sha256 payload) :payload payload}))))

(defn- parse-payload
  ([payload] (parse-payload payload max-archive-bytes))
  ([payload byte-limit]
  (when-not (and (string? payload) (<= (alength (files/utf8 payload)) byte-limit))
    (fail! :session/archive-size))
  (loop [characters (seq payload) depth 0 quoted? false escaped? false]
    (when (> depth 100) (fail! :session/archive-depth))
    (when-let [c (first characters)]
      (cond
        escaped? (recur (next characters) depth quoted? false)
        (and quoted? (= c \\)) (recur (next characters) depth true true)
        (= c \") (recur (next characters) depth (not quoted?) false)
        quoted? (recur (next characters) depth true false)
        (#{\{ \[ \(} c) (recur (next characters) (inc depth) false false)
        (#{\} \] \)} c) (recur (next characters) (dec depth) false false)
        :else (recur (next characters) depth false false))))
  (with-open [reader (PushbackReader. (StringReader. payload))]
    (let [eof (Object.) options {:eof eof :readers {} :default (fn [_ _] (fail! :session/archive-format))}
          value (edn/read options reader)]
      (when-not (identical? eof (edn/read options reader)) (fail! :session/archive-format))
      (when-not (= payload (files/encode value)) (fail! :session/archive-canonical))
      value))))

(defn- validate-archive! [id archive]
  (when-not (and (= 1 (:format archive)) (= id (files/digest archive))
                 (vector? (:events archive)) (seq (:events archive))
                 (vector? (:installations archive)) (vector? (:continuations archive)))
    (fail! :session/archive-format))
  (sessions/valid-id! (:session/id archive))
  (let [facts (:events archive) identities (into {} (map (juxt :revision identity) (:installations archive)))]
    (when-not (and (= (count facts) (count (distinct (map :event/id facts))))
                   (every? #(and (string? (:event/id %)) (= 1 (:event/format %))) facts)
                   (every? (fn [event]
                             (and (or (not (:session/id event)) (= (:session/id archive) (:session/id event)))
                                  (or (not= :turn/start (:event/type event))
                                      (let [identity (get identities (:revision event))]
                                        (and (= (:bundle-id identity) (:bundle-id event))
                                             (string? (:host-build-id identity))))))) facts))
      (fail! :session/archive-identity))
    (agent/replay facts))
  archive)

(defn inspect-archive [envelope]
  (when-not (and (map? envelope) (= 1 (:format envelope)) (= "canonical-edn" (:encoding envelope))
                 (string? (:payload envelope)) (= (:sha256 envelope) (files/sha256 (:payload envelope))))
    (fail! :session/archive-digest))
  (let [{:keys [format kind root archives] :as bundle} (parse-payload (:payload envelope))]
    (when-not (and (= 1 format) (= "harness-session-bundle" kind) (string? root)
                   (map? archives) (<= 1 (count archives) 1024))
      (fail! :session/archive-format))
    (doseq [[id archive] archives] (validate-archive! id archive))
    (when-not (= (set (keys archives)) (reachable root archives)) (fail! :session/archive-origin))
    bundle))

(defn import-session!
  "Start a new conversation from a closed boundary; preserve originals as data.
  Imported commands, inbox items and continuations are never scheduled."
  [s target-id envelope through]
  (sessions/valid-id! target-id)
  (when (and through (not (pos-int? through))) (fail! :session/fork-boundary))
  (let [{:keys [root archives]} (inspect-archive envelope)
        archive (get archives root)
        snapshot (or (sessions/closed-snapshot (:events archive) through) (fail! :session/fork-boundary))
        event (assoc snapshot :event/id (str "import/" (files/digest target-id)) :event/type :session/imported
                              :session/id target-id :source/archive root :source/session (:session/id archive)
                              :source/host-build-ids (vec (distinct (keep :host-build-id (:installations archive)))))]
    (store/transaction!
     s (fn [s]
         (when (and (seq (store/events s target-id)) (not (store/event s target-id (:event/id event))))
           (fail! :session/exists))
         (doseq [[digest value] archives]
           (when-let [old (store/meta-value s (archive-key digest))]
             (when-not (= old value) (fail! :session/archive-conflict)))
           (store/set-meta! s (archive-key digest) value))
         (sessions/record! s target-id event)
         (select-keys event [:session/id :source/archive :source/session :source/seq :source/digest :source/host-build-ids])))))

(defn export-file! [s id destination]
  (let [value (export-session s id) bytes (files/utf8 (files/encode value)) path (files/path destination)]
    ;; The encoded envelope escapes the payload again. Enforce the reader's
    ;; bound before creating a file so every successful export is readable.
    (when (> (alength bytes) max-archive-file-bytes) (fail! :session/archive-size))
    (Files/createFile path (into-array FileAttribute
                                      [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))]))
    (with-open [channel (FileChannel/open path (into-array OpenOption [StandardOpenOption/WRITE]))]
      (let [buffer (ByteBuffer/wrap bytes)] (while (.hasRemaining buffer) (.write channel buffer)))
      (.force channel true))
    {:path (str path) :bytes (alength bytes) :sha256 (files/sha256 bytes) :session/id id}))

(defn read-archive-file [path]
  ;; The outer envelope can be larger than the payload because EDN escapes it.
  (parse-payload (files/read-bounded path max-archive-file-bytes) max-archive-file-bytes))
