(ns plugin
  (:require [clojure.string :as str]))

;; compile_labels
;;
;; Nested effect workflow, one effect per step:
;;   1. Read the source file in full (continuing via :offset when the first
;;      read window did not reach the end of the file).
;;   2. Read the target file to observe its version ("absent" when missing).
;;   3. Write the sorted labels to the target with expected_version pinned to
;;      the observed version; the literal version "absent" creates the file
;;      when it did not exist.
;;   4. Run /usr/bin/wc -l on the target and require the counted lines to
;;      equal the number of labels written.
;; The source file is never modified; writing the labels replaces the target.

(def ^:private read-limit
  "Lines requested per read effect. The workspace read effect enforces a
   window cap and rejects larger requests with workspace/window, so this
   stays at the observed safe window of 200 lines; continuation reads via
   :offset cover larger files."
  200)

(def ^:private max-source-reads
  "Upper bound on continuation reads before failing honestly. One invocation
   allows at most 32 nested steps; 24 source reads plus target read, write
   and verification exec stay inside that budget."
  24)

(defn- fail!
  "Abort the step with an honest failure message."
  [message]
  (throw (ex-info message {})))

(defn- effect-error!
  "Fail when an effect entry reports an error object (entry or result level)."
  [entry what]
  (let [error (or (:error entry) (:error (:result entry)))]
    (when error
      (fail! (str what " failed: " (pr-str error))))))

(defn- result-map!
  "Fail unless the effect produced a result object; return that object."
  [entry what]
  (effect-error! entry what)
  (let [result (:result entry)]
    (when-not (map? result)
      (fail! (str what " returned no result object")))
    result))

(defn- normalise
  "Trim one line, then lowercase it."
  [line]
  (str/lower-case (str/trim line)))

(defn- collect-labels
  "Trimmed, lowercased, non-blank, de-duplicated, lexicographically sorted
   labels from every source-read result, in read order."
  [source-reads]
  (->> source-reads
       (mapcat #(map :text (:lines (:result %))))
       (map normalise)
       (remove str/blank?)
       (distinct)
       (sort)
       (vec)))

(defn- labels-content
  "Labels joined with LF plus one final LF; the empty string when none."
  [labels]
  (if (seq labels)
    (str (str/join "\n" labels) "\n")
    ""))

(defn- write-arguments
  "Write the labels pinned to the observed target version; the read tool
   reports the literal version \"absent\" for a missing file, which the
   write effect accepts to create the file."
  [target labels target-result]
  (let [version (:version target-result)]
    (when-not (string? version)
      (fail! "target read returned no version to pin the write to"))
    {:path target
     :content (labels-content labels)
     :expected_version version}))

(defn- verified-count!
  "Parse the wc -l stdout of a successful exec result and require that the
   counted lines equal the number of labels written."
  [exec-result labels target]
  (when-not (= (:status exec-result) "exited")
    (fail! (str "verification command did not exit normally (status "
                (pr-str (:status exec-result)) ")")))
  (when-not (= (:exit_code exec-result) 0)
    (fail! (str "verification command failed with exit code "
                (pr-str (:exit_code exec-result)))))
  (when-not (:output_complete exec-result)
    (fail! "verification command output was not captured completely"))
  (when (:truncated (:stdout exec-result))
    (fail! "verification command stdout was truncated"))
  (let [text (get-in exec-result [:stdout :text] "")
        trimmed (str/trim text)]
    (when (str/blank? trimmed)
      (fail! "verification command produced no parsable output"))
    (let [token (first (str/split trimmed #"\s+"))
          counted (try
                    (Long/parseLong ^String token)
                    (catch Exception _ nil))]
      (when-not (integer? counted)
        (fail! (str "cannot parse wc -l output: " (pr-str text))))
      (when-not (= counted (count labels))
        (fail! (str "verification mismatch: wc -l reported " counted
                    " lines in " target " but " (count labels)
                    " labels were written")))
      counted)))

(defn- source-read?
  [source entry]
  (and (= (:tool entry) "read")
       (= (:path (:arguments entry)) source)))

(defn- target-read?
  [target entry]
  (and (= (:tool entry) "read")
       (= (:path (:arguments entry)) target)))

(defn step
  [{:keys [input results]}]
  (let [source (:source input)
        target (:target input)]
    (when (or (not (string? source)) (not (string? target))
              (str/blank? source) (str/blank? target))
      (fail! "source and target must be non-empty strings"))
    (when (or (str/starts-with? source "/") (str/starts-with? target "/"))
      (fail! "source and target must be relative workspace paths"))
    (when (= source target)
      (fail! "writing the target would modify the source"))
    (let [source-reads (filterv #(source-read? source %) results)
          target-read (first (filter #(target-read? target %) results))
          write-entry (first (filter #(= (:tool %) "write") results))
          exec-entry (first (filter #(= (:tool %) "exec") results))]
      (cond
        ;; Step 1: read the source; continue while next-offset points at
        ;; unread lines, fail on truncation that cannot be continued.
        (empty? source-reads)
        {:type "call" :tool "read" :arguments {:path source :limit read-limit}}

        :else
        (let [source-result (result-map! (peek source-reads) "source read")
              next-offset (long (:next-offset source-result 0))]
          (cond
            (and (:truncated source-result) (zero? next-offset))
            (fail! (str "read of source " source " was truncated"))

            (pos? next-offset)
            (if (>= (count source-reads) max-source-reads)
              (fail! (str "source " source " could not be read completely"))
              {:type "call" :tool "read"
               :arguments {:path source :offset next-offset :limit read-limit}})

            :else
            (let [labels (collect-labels source-reads)]
              (cond
                ;; Step 2: observe the target version (or its absence).
                (nil? target-read)
                {:type "call" :tool "read"
                 :arguments {:path target :limit read-limit}}

                ;; Step 3: write the labels pinned to the observed version.
                (nil? write-entry)
                (let [target-result (result-map! target-read "target read")]
                  {:type "call" :tool "write"
                   :arguments (write-arguments target labels target-result)})

                ;; Step 4: verify the written file with /usr/bin/wc -l.
                (nil? exec-entry)
                (let [write-result (result-map! write-entry "target write")]
                  (when-not (#{"applied" "reconciled"} (:status write-result))
                    (fail! (str "write of " target " did not apply (status "
                                (pr-str (:status write-result)) ")")))
                  {:type "call" :tool "exec"
                   :arguments {:argv ["/usr/bin/wc" "-l" target]}})

                ;; Done: report the verified result.
                :else
                (let [exec-result (result-map! exec-entry "verification command")
                      counted (verified-count! exec-result labels target)]
                  {:type "done"
                   :output {:labels labels
                            :count counted
                            :target target
                            :verified_lines counted}})))))))))
