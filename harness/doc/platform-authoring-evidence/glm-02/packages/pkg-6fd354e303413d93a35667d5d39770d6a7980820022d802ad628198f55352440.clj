(ns plugin)

(defn- fail [message]
  (throw (ex-info message {})))

(defn- error-text [result]
  (pr-str (:error result)))

(defn- paths
  "Validate the tool input and return [source target]."
  [input]
  (when-not (map? input)
    (fail "Input must be an object with string fields source and target"))
  (let [source (:source input)
        target (:target input)]
    (when-not (string? source)
      (fail "source must be a string (relative workspace path)"))
    (when-not (string? target)
      (fail "target must be a string (relative workspace path)"))
    (when (clojure.string/blank? source)
      (fail "source must be a non-empty relative workspace path"))
    (when (clojure.string/blank? target)
      (fail "target must be a non-empty relative workspace path"))
    (when (= source target)
      (fail "source and target must be different paths (the source file is never modified)"))
    [source target]))

(defn- checked-read-lines
  "Validate a read result and return every line trimmed and lowercased."
  [result what expected-path]
  (when-not (map? result)
    (fail (str what " read returned an unusable result")))
  (when (:error result)
    (fail (str what " read failed: " (error-text result))))
  (when (and (some? expected-path) (not= expected-path (:path result)))
    (fail (str what " read returned a result for a different path: " (pr-str (:path result)))))
  (let [lines (:lines result)
        truncated (:truncated result)
        next-offset (or (:next-offset result) 0)
        total (:total-lines result)]
    (when-not (sequential? lines)
      (fail (str what " read returned no lines")))
    (when truncated
      (fail (str what " read was truncated; refusing to continue with partial contents")))
    (when (pos? next-offset)
      (fail (str what " read is incomplete (next offset " next-offset "); refusing to continue with partial contents")))
    (when-not (and (int? total) (= total (count lines)))
      (fail (str what " read is inconsistent (total-lines " (pr-str total) " vs " (count lines) " lines); refusing to continue")))
    (mapv (fn [line]
            (clojure.string/lower-case (clojure.string/trim (str (:text line)))))
          lines)))

(defn- labels-of
  "Blank-free, duplicate-free, lexicographically sorted labels."
  [processed-lines]
  (vec (sort (distinct (remove clojure.string/blank? processed-lines)))))

(defn- content-of
  "LF-joined labels with one final LF; empty for no labels."
  [labels]
  (if (empty? labels)
    ""
    (str (clojure.string/join "\n" labels) "\n")))

(defn- wc-line-count
  "Parse the line count from wc -l stdout text, or nil."
  [text]
  (when (string? text)
    (let [trimmed (clojure.string/trim text)]
      (when-not (clojure.string/blank? trimmed)
        (let [token (first (clojure.string/split trimmed #"\s+"))]
          (when (and token (re-matches #"[0-9]+" token))
            (Integer/parseInt token)))))))

(defn step [{:keys [input results]}]
  (let [n (count results)]
    (cond
      (zero? n)
      (let [[source _] (paths input)]
        {:type "call"
         :tool "read"
         :arguments {:path source}})

      (= 1 n)
      (let [[source target] (paths input)]
        (checked-read-lines (:result (nth results 0)) "Source" source)
        {:type "call"
         :tool "read"
         :arguments {:path target}})

      (= 2 n)
      (let [[source target] (paths input)
            labels (labels-of (checked-read-lines (:result (nth results 0)) "Source" source))
            r1 (:result (nth results 1))]
        (when-not (map? r1)
          (fail "Target read returned an unusable result"))
        (when (:error r1)
          (fail (str "Target read failed: " (error-text r1))))
        (when-not (= target (:path r1))
          (fail (str "Target read returned a result for a different path: " (pr-str (:path r1)))))
        (let [version (:version r1)]
          (when-not (string? version)
            (fail "Target read returned no usable version"))
          {:type "call"
           :tool "write"
           :arguments {:path target
                       :content (content-of labels)
                       :expected_version version}}))

      (= 3 n)
      (let [[_ target] (paths input)
            r2 (:result (nth results 2))]
        (when-not (map? r2)
          (fail "Write returned an unusable result"))
        (when (:error r2)
          (fail (str "Write of the labels file failed: " (error-text r2))))
        (when-not (= target (:path r2))
          (fail (str "Write reported a different path: " (pr-str (:path r2)))))
        (when (and (some? (:status r2))
                   (not (#{"applied" "reconciled"} (:status r2))))
          (fail (str "Write reported an unexpected status: " (pr-str (:status r2)))))
        {:type "call"
         :tool "exec"
         :arguments {:argv ["/usr/bin/wc" "-l" target]}})

      (= 4 n)
      (let [[_ target] (paths input)
            labels (labels-of (checked-read-lines (:result (nth results 0)) "Source" nil))
            expected (count labels)
            r3 (:result (nth results 3))]
        (when-not (map? r3)
          (fail "Verification command returned an unusable result"))
        (when (:error r3)
          (fail (str "Verification command reported an error: " (error-text r3))))
        (when (:recovered r3)
          (fail "Verification command outcome is unknown (interrupted); refusing to claim success"))
        (when (= "unknown" (:status r3))
          (fail "Verification command status is unknown; refusing to claim success"))
        (when-not (:output_complete r3)
          (fail "Verification command output is incomplete; refusing to claim success"))
        (let [code (:exit_code r3)]
          (when-not (and (int? code) (zero? code))
            (fail (str "Verification command failed (exit code " (pr-str code) ")"))))
        (let [stdout (:stdout r3)]
          (when-not (map? stdout)
            (fail "Verification command produced no stdout"))
          (when (:truncated stdout)
            (fail "Verification command stdout is truncated; refusing to claim success"))
          (let [text (str (:text stdout))
                trimmed (clojure.string/trim text)
                verified (wc-line-count text)]
            (when-not (int? verified)
              (fail (str "Could not parse a line count from the wc -l output: " (pr-str text))))
            (when-not (= verified expected)
              (fail (str "Verification mismatch: wc -l reported " verified " line(s) but " expected " label(s) were written")))
            (when-not (clojure.string/ends-with? trimmed (str " " target))
              (fail (str "wc -l output does not end with the expected path: " (pr-str trimmed))))
            {:type "done"
             :output {:labels labels
                      :count expected
                      :target target
                      :verified_lines verified}})))

      :else
      (fail "Unexpected effect history length"))))
