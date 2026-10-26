(ns ca.jhuo.harness.workspace
  "Text transformations are values -> values. The functions ending in ! own
  workspace I/O; callers serialize mutations and commands with :mutex."
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.schema :as schema]
            [clojure.string :as str])
  (:import [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.charset StandardCharsets CodingErrorAction]
           [java.nio.file Files Path LinkOption OpenOption StandardOpenOption
            StandardCopyOption CopyOption FileAlreadyExistsException]
           [java.nio.file.attribute FileAttribute PosixFilePermission]))

(def defaults
  {:file-bytes 4194304 :read-lines 200 :max-read-lines 2000 :read-bytes 65536
   :search-results 100 :max-search-results 1000 :search-bytes 4194304
   :search-timeout-ms 10000 :instruction-bytes 65536})

(defn fail! [code & [details]]
  (throw (ex-info (name code) (merge {:error/type code} details))))

(defn check-context! [{:keys [cancelled? deadline-ms clock]
                      :or {cancelled? (constantly false) clock #(System/currentTimeMillis)}}]
  (when (cancelled?) (fail! :task/cancelled))
  (when (and deadline-ms (>= (clock) deadline-ms)) (fail! :task/deadline)))

(defn executable! [command]
  (let [p (files/path command)
        candidates (if (.isAbsolute p) [p]
                       (map #(.resolve (files/path %) command)
                            (str/split (or (System/getenv "PATH") "") #":")))]
    (or (some #(when (and (Files/isRegularFile % (make-array LinkOption 0))
                         (Files/isExecutable %))
                 (str (.toRealPath ^Path % (make-array LinkOption 0)))) candidates)
        (fail! :workspace/executable {:reason command}))))

(defn open! [root {:keys [rg limits]}]
  (let [root (.toRealPath (files/path root) (make-array LinkOption 0))
        limits (merge defaults limits)]
    (when-not (Files/isDirectory root (make-array LinkOption 0)) (fail! :workspace/root))
    (doseq [k (keys defaults)]
      (when-not (and (integer? (get limits k)) (<= 1 (get limits k) (dec Integer/MAX_VALUE)))
        (fail! :workspace/config {:reason (name k)})))
    {:root root :mutex (Object.) :limits limits :rg (executable! (or rg "rg"))}))

(defn target!
  "Resolve a relative path, rejecting metadata and every existing symlink.
  The owned-workspace contract excludes uncooperative concurrent path changes."
  ([workspace relative] (target! workspace relative false))
  ([{:keys [^Path root]} relative directory?]
   (when-not (and (string? relative) (not (str/blank? relative))
                  (not (str/includes? relative "\u0000")))
     (fail! :workspace/path))
   (let [p (files/path relative)
         parts (str/split relative #"/" -1)]
     (when (or (.isAbsolute p)
               (and (not (and directory? (= "." relative)))
                    (some #{"" "." ".." ".git" ".cordure"} parts)))
       (fail! :workspace/path {:path relative}))
     (let [target (.normalize (.resolve root p))]
       (when-not (.startsWith target root) (fail! :workspace/path {:path relative}))
       (loop [node target]
         (when-not (= node root)
           (when (Files/isSymbolicLink node) (fail! :workspace/symlink {:path relative}))
           (recur (.getParent node))))
       (when (and directory? (not (Files/isDirectory target (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))))
         (fail! :workspace/not-directory {:path relative}))
       target))))

(defn- text! [bytes]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        text (try (str (.decode decoder (ByteBuffer/wrap bytes)))
                  (catch java.nio.charset.CharacterCodingException _ (fail! :workspace/encoding)))]
    (when (str/includes? text "\u0000") (fail! :workspace/binary))
    text))

(defn snapshot! [workspace relative]
  (let [target (target! workspace relative)]
    (if (Files/notExists target (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
      {:path relative :version "absent"}
      (do
        (when-not (Files/isRegularFile target (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
          (fail! :workspace/not-file {:path relative}))
        (with-open [in (Files/newInputStream target (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
          (let [bound (get-in workspace [:limits :file-bytes])
                bytes (.readNBytes in (int (inc bound)))]
            (when (> (alength bytes) bound) (fail! :workspace/file-limit {:path relative :limit bound}))
            {:path relative :version (files/sha256 bytes) :content (text! bytes)
             :permissions (->> (Files/getPosixFilePermissions target (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
                               (map #(.name ^PosixFilePermission %)) sort vec)}))))))

(defn lines [text]
  (if (empty? text) []
      (let [xs (str/split text #"\n" -1)]
        (mapv #(str/replace % #"\r$" "") (if (str/ends-with? text "\n") (pop xs) xs)))))

(defn window
  "Return complete lines with an explicit continuation; never split UTF-8."
  [text offset limit byte-limit]
  (let [all (lines text) total (count all)]
    (when-not (and (integer? offset) (pos? offset) (integer? limit) (pos? limit))
      (fail! :workspace/window))
    (when (> offset (inc total)) (fail! :workspace/offset {:limit total}))
    (loop [i (dec offset) result [] bytes 0]
      (if (or (>= i total) (= limit (count result)))
        {:lines result :total-lines total :truncated (< i total)
         :next-offset (if (< i total) (inc i) 0)}
        (let [line (nth all i) size (inc (alength (files/utf8 line)))]
          (if (> (+ bytes size) byte-limit)
            (if (empty? result) (fail! :workspace/line-limit {:limit byte-limit :line (inc i)})
                {:lines result :total-lines total :truncated true :next-offset (inc i)})
            (recur (inc i) (conj result {:number (inc i) :text line}) (+ bytes size))))))))

(defn instructions! [workspace relative]
  (let [target (target! workspace relative)
        root (:root workspace)
        dirs (loop [dir (.getParent target) result []]
               (if (nil? dir) result
                   (let [result (conj result dir)]
                     (if (= dir root) (reverse result) (recur (.getParent dir) result)))))]
    (loop [dirs dirs result [] bytes 0]
      (if-let [dir (first dirs)]
        (let [p (str (.relativize ^Path root (.resolve ^Path dir "AGENTS.md")))
              snapshot (snapshot! workspace p)
              content (:content snapshot)
              bytes (+ bytes (if content (alength (files/utf8 content)) 0))]
          (when (> bytes (get-in workspace [:limits :instruction-bytes]))
            (fail! :workspace/instruction-limit))
          (recur (rest dirs) (cond-> result content (conj (select-keys snapshot [:path :version :content]))) bytes))
        result))))

(defn read! [workspace {:keys [path offset limit] :or {offset 1}} context]
  (check-context! context)
  (let [limit (or limit (get-in workspace [:limits :read-lines]))]
    (when (> limit (get-in workspace [:limits :max-read-lines])) (fail! :workspace/window))
    (let [snapshot (snapshot! workspace path)]
      (merge (select-keys snapshot [:path :version])
             {:instructions (instructions! workspace path)}
             (window (or (:content snapshot) "") offset limit (get-in workspace [:limits :read-bytes]))))))

(defn- occurrences [^String text ^String pattern]
  (loop [from 0 found []]
    (let [i (.indexOf text pattern (int from))]
      (if (neg? i) found
          (if (= 2 (count found)) found (recur (inc i) (conj found i)))))))

(defn- preview [s] (subs s 0 (min 2048 (count s))))

(defn edit-content
  "Validate all literal edits against one original value, then apply backwards."
  [text edits]
  (when-not (and (vector? edits) (<= 1 (count edits) 32)) (fail! :workspace/edits))
  (let [bom (if (str/starts-with? text "\uFEFF") "\uFEFF" "")
        text (subs text (count bom))
        endings (set (re-seq #"\r\n|\r|\n" text))
        _ (when (or (> (count endings) 1) (endings "\r")) (fail! :workspace/line-endings))
        crlf? (endings "\r\n")
        original (str/replace text "\r\n" "\n")
        replacements
        (mapv (fn [{:keys [old_text new_text]}]
                (when-not (and (string? old_text) (seq old_text) (string? new_text)
                               (not= old_text new_text)) (fail! :workspace/edits))
                (let [old (str/replace old_text "\r\n" "\n") new (str/replace new_text "\r\n" "\n")
                      matches (occurrences original old)]
                  (when (or (str/includes? old "\r") (str/includes? new "\r")) (fail! :workspace/line-endings))
                  (when-not (= 1 (count matches))
                    (fail! (if (empty? matches) :workspace/edit-not-found :workspace/edit-ambiguous)))
                  {:start (first matches) :end (+ (first matches) (count old)) :old old :new new})) edits)
        sorted (sort-by :start replacements)]
    (doseq [[a b] (partition 2 1 sorted)]
      (when (< (:start b) (:end a)) (fail! :workspace/edit-overlap)))
    (let [changed (reduce (fn [s {:keys [start end new]}] (str (subs s 0 start) new (subs s end))) original (reverse sorted))]
      {:content (str bom (if crlf? (str/replace changed "\n" "\r\n") changed))
       :changes (mapv (fn [{:keys [start old new]}]
                        {:line (inc (count (filter #{\newline} (subs original 0 start))))
                         :old (preview old) :new (preview new)
                         :truncated (or (> (count old) 2048) (> (count new) 2048))}) sorted)})))

(defn- seen-instructions [context initial]
  (into (set (map #(select-keys % [:path :version]) initial))
        (comp (filter #(= :tool (:role %)))
              (mapcat #(concat (get-in % [:content :instructions])
                               (get-in % [:content :error :details :instructions])))
              (map #(select-keys % [:path :version])))
        (get-in context [:state :messages])))

(defn prepare-mutation!
  [{:keys [mutex] :as workspace} operation {:keys [path expected_version content edits]} context]
  (check-context! context)
  (locking mutex
    (let [before (snapshot! workspace path)
          instructions (instructions! workspace path)
          seen (seen-instructions context (:initial-instructions workspace))]
      (when-not (every? #(contains? seen (select-keys % [:path :version])) instructions)
        (fail! :workspace/instructions-required {:instructions instructions}))
      (when-not (= expected_version (:version before))
        (fail! :workspace/stale {:path path :expected-version expected_version :actual-version (:version before)}))
      (when (and (= operation :edit) (= "absent" (:version before))) (fail! :workspace/not-file {:path path}))
      (let [changed (if (= operation :edit) (edit-content (:content before) edits)
                        {:content content :changes [{:line 1 :old (preview (or (:content before) ""))
                                                     :new (preview content)
                                                     :truncated (or (> (count (or (:content before) "")) 2048)
                                                                    (> (count content) 2048))}]})
            bytes (files/utf8 (:content changed))]
        (when (> (alength bytes) (get-in workspace [:limits :file-bytes])) (fail! :workspace/file-limit))
        (when-not (= (:content changed) (text! bytes)) (fail! :workspace/encoding))
        (merge changed {:path path :before-version (:version before) :version (files/sha256 bytes)
                        :permissions (:permissions before)
                        :instructions (mapv #(select-keys % [:path :version]) instructions)})))))

(defn- publish-file! [workspace {:keys [path before-version content permissions]}]
  (let [target (target! workspace path)
        parent (files/mkdirs! (.getParent target))
        _ (target! workspace path)
        temporary (Files/createTempFile parent ".cordure-" ".tmp" (make-array FileAttribute 0))]
    (try
      (with-open [channel (FileChannel/open temporary (into-array OpenOption [StandardOpenOption/WRITE LinkOption/NOFOLLOW_LINKS]))]
        (let [buffer (ByteBuffer/wrap (files/utf8 content))]
          (while (.hasRemaining buffer) (.write channel buffer)))
        (when permissions
          (Files/setPosixFilePermissions temporary (set (map #(PosixFilePermission/valueOf %) permissions))))
        (.force channel true))
      (when-let [fault (:fault workspace)] (fault :workspace-before-publish {:path path}))
      (if (= "absent" before-version)
        (try (Files/createLink target temporary)
             (catch FileAlreadyExistsException _ (fail! :workspace/stale {:path path})))
        (Files/move temporary target (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))
      (files/sync-directory! parent)
      (finally (Files/deleteIfExists temporary)))))

(defn mutate! [{:keys [mutex] :as workspace} prepared context recovering?]
  (locking mutex
    (let [current (snapshot! workspace (:path prepared))
          result (select-keys prepared [:path :before-version :version :changes])]
      (cond
        (and recovering? (= (:version current) (:version prepared))) (assoc result :status "reconciled")
        (not= (:version current) (:before-version prepared))
        (fail! :workspace/stale {:path (:path prepared) :expected-version (:before-version prepared)
                                :actual-version (:version current)})
        :else
        (do
          (check-context! context)
          (when-not (= (:instructions prepared)
                       (mapv #(select-keys % [:path :version]) (instructions! workspace (:path prepared))))
            (fail! :workspace/instructions-changed))
          (publish-file! workspace prepared)
          ;; A committed write returns its receipt even if cancellation raced the rename.
          (when-let [fault (:fault workspace)] (fault :workspace-published prepared))
          (assoc result :status "applied"))))))

(defn glob-pattern
  "The small documented glob vocabulary: *, **, ?, and literal characters.
  Match a basename when the pattern contains no slash; **/ includes zero dirs."
  [pattern]
  (when (or (str/blank? pattern) (> (count pattern) 512) (re-find #"[\[\]{}\\]" pattern))
    (fail! :workspace/glob-pattern {:reason "Supported glob syntax is *, **, ? and literal characters."}))
  (re-pattern
   (str "^" (when-not (str/includes? pattern "/") "(?:.*/)?")
        (loop [remaining pattern result ""]
          (cond
            (empty? remaining) result
            (str/starts-with? remaining "**/") (recur (subs remaining 3) (str result "(?:.*/)?"))
            (str/starts-with? remaining "**") (recur (subs remaining 2) (str result ".*"))
            :else (recur (subs remaining 1)
                         (str result (case (first remaining) \* "[^/]*" \? "[^/]"
                                           (java.util.regex.Pattern/quote (subs remaining 0 1))))))) "$")))

(defn search! [workspace kind {:keys [path pattern literal limit] :or {path "."}} context]
  (check-context! context)
  (let [target (target! workspace path (or (= kind :glob) (= path ".")))
        options (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])]
    (when-not (or (Files/isDirectory target options)
                  (and (= kind :grep) (Files/isRegularFile target options)))
      (fail! :workspace/search-path {:path path :expected "regular file or directory"})))
  (let [limit (or limit (get-in workspace [:limits :search-results]))
        _ (when-not (<= 1 limit (get-in workspace [:limits :max-search-results])) (fail! :workspace/search-limit))
        glob (when (= kind :glob) (glob-pattern pattern))
        argv (into [(:rg workspace) "--no-config" "--no-require-git" "--hidden" "--glob" "!.git" "--glob" "!.cordure"]
                   (case kind :glob ["--files" "--null" "--" path]
                         :grep (cond-> ["--json" "--line-number" "--color=never"]
                                 literal (conj "--fixed-strings")
                                 true (into ["--" pattern path]))))
        timeout (min (get-in workspace [:limits :search-timeout-ms])
                     (if-let [deadline (:deadline-ms context)] (max 1 (- deadline (System/currentTimeMillis))) Long/MAX_VALUE))
        result (process/run! {:argv argv :directory (:root workspace) :environment {"PATH" "/usr/bin:/bin" "LANG" "C.UTF-8"}
                              :timeout-ms timeout :output-bytes (get-in workspace [:limits :search-bytes])
                              :cancelled? (or (:cancelled? context) (constantly false))})
        _ (when-not (and (= :exited (:status result)) (#{0 1} (:exit result)))
            (fail! :workspace/search-failed {:status (:status result) :exit (:exit result)
                                             :diagnostic (preview (:stderr result))}))
        normalize-path #(let [relative (str/replace % #"^\./" "")] (target! workspace relative) relative)
        values (if (= kind :glob)
                 (->> (str/split (:stdout result) #"\u0000") (remove empty?) (map normalize-path)
                      (filter #(re-matches glob %)) distinct sort vec)
                 (->> (str/split-lines (:stdout result))
                      (map schema/read-json) (filter #(= "match" (:type %)))
                      (mapv (fn [{:keys [data]}]
                              (let [p (get-in data [:path :text]) text (get-in data [:lines :text])]
                                (when-not (and (string? p) (string? text)) (fail! :workspace/encoding))
                                {:path (normalize-path p) :line (:line_number data)
                                 :text (preview (str/replace text #"[\r\n]+$" ""))
                                 :truncated (> (count text) 2048)})))
                      (sort-by (juxt :path :line)) vec))]
    {:results (vec (take limit values)) :complete (<= (count values) limit)
     :total (count values)}))
