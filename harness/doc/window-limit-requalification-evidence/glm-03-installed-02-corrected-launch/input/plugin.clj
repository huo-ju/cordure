(ns plugin
  (:require [clojure.string :as str]))

(def ^:private max-source-pages 24)

(defn- fail [message]
  (throw (ex-info (str message) {})))

(defn- entries-for-path [results path]
  (filterv (fn [entry]
             (and (= "read" (:tool entry))
                  (= path (get-in entry [:arguments :path]))))
           results))

(defn- entry-for-tool [results tool]
  (some (fn [entry] (when (= tool (:tool entry)) entry))
        results))

(defn- check-error [result what]
  (when (:error result)
    (fail (str what " failed: " (pr-str (:error result))))))

(defn- check-source-reads [results source]
  (doseq [entry (entries-for-path results source)]
    (let [result (:result entry)]
      (when (nil? result)
        (fail "Source read returned no result"))
      (check-error result "Source read")
      (when (:truncated result)
        (fail (str "Source read of " (pr-str source)
                   " was truncated; refusing to fabricate labels"))))))

(defn- sorted-labels [results source]
  (->> (mapcat (fn [entry] (map :text (:lines (:result entry))))
               (entries-for-path results source))
       (map #(str/lower-case (str/trim (str %))))
       (remove str/blank?)
       distinct
       sort))

(defn- output-content [labels]
  (if (seq labels)
    (str (str/join "\n" labels) "\n")
    ""))

(defn- parse-wc-lines [text]
  (let [trimmed (str/trim (str text))
        token (first (remove str/blank? (str/split trimmed #"\s+")))]
    (when-not (and token (re-matches #"[0-9]+" token))
      (fail (str "Cannot parse wc -l output: " (pr-str text))))
    (Long/parseLong token)))

(defn step [{:keys [input results]}]
  (let [source (:source input)
        target (:target input)]
    (when (or (not (string? source)) (str/blank? source)
              (not (string? target)) (str/blank? target))
      (fail "source and target must be non-empty strings"))
    (when (= source target)
      (fail "source and target must be different; writing would modify the source"))
    (let [src-reads (entries-for-path results source)
          last-src (peek src-reads)
          tgt-entry (first (entries-for-path results target))
          write-entry (entry-for-tool results "write")
          exec-entry (entry-for-tool results "exec")]
      (cond
        (empty? src-reads)
        {:type "call" :tool "read" :arguments {:path source}}

        :else
        (do
          (check-source-reads results source)
          (cond
            (pos? (:next-offset (:result last-src) 0))
            (if (>= (count src-reads) max-source-pages)
              (fail (str "Source file " (pr-str source)
                         " needs more than " max-source-pages " read pages"))
              {:type "call" :tool "read"
               :arguments {:path source
                           :offset (:next-offset (:result last-src))}})

            (nil? tgt-entry)
            {:type "call" :tool "read" :arguments {:path target}}

            (nil? write-entry)
            (let [tgt-result (:result tgt-entry)]
              (check-error tgt-result "Target read")
              (let [version (:version tgt-result)]
                (when (nil? version)
                  (fail (str "Target read of " (pr-str target) " returned no version"))
                  :ignored)
                (let [labels (sorted-labels results source)
                      content (output-content labels)]
                  {:type "call" :tool "write"
                   :arguments {:path target
                               :content content
                               :expected_version version}})))

            (nil? exec-entry)
            (let [write-result (:result write-entry)]
              (check-error write-result "Write")
              (when-not (contains? #{"applied" "reconciled"} (:status write-result))
                (fail (str "Unexpected write status: " (pr-str (:status write-result)))))
              {:type "call" :tool "exec"
               :arguments {:argv ["/usr/bin/wc" "-l" target]}})

            :else
            (let [exec-result (:result exec-entry)]
              (check-error exec-result "Verification command")
              (when-not (contains? #{"exited" "completed"} (:status exec-result))
                (fail (str "Verification command did not complete: status="
                           (pr-str (:status exec-result))
                           " reason=" (pr-str (:reason exec-result)))))
              (when-not (= 0 (:exit_code exec-result))
                (fail (str "Verification command exit code "
                           (pr-str (:exit_code exec-result))
                           " stderr=" (pr-str (get-in exec-result [:stderr :text])))))
              (when-not (:output_complete exec-result)
                (fail "Verification output incomplete (output_complete is false)"))
              (let [stdout (:stdout exec-result)]
                (when (nil? stdout)
                  (fail "Verification produced no stdout to check"))
                (when (:truncated stdout)
                  (fail "Verification stdout was truncated"))
                (let [labels (sorted-labels results source)
                      n (count labels)
                      wc-lines (parse-wc-lines (:text stdout))]
                  (when-not (= n wc-lines)
                    (fail (str "Verification mismatch: wc -l reported " wc-lines
                               " lines but " n " labels were written")))
                  {:type "done"
                   :output {:labels labels
                            :count n
                            :target target
                            :verified_lines wc-lines}})))))))))
