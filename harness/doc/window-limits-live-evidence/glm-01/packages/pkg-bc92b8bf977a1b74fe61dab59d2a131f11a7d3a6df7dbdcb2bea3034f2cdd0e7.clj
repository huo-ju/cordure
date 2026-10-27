(ns plugin
  (:require [clojure.string :as str]))

(def page-limit 2000)

(def absent-version "absent")

(defn fail [msg]
  (throw (ex-info msg {})))

(defn effect-result [entry]
  (let [r (:result entry)]
    (if (map? r) r {})))

(defn check-error [entry label]
  (when-some [e (:error (effect-result entry))]
    (fail (str label " failed: " (pr-str e)))))

(defn valid-path? [s]
  (and (string? s)
       (not (str/blank? s))
       (not (str/starts-with? s "/"))
       (not (str/starts-with? s "\\"))
       (not (re-find #"^[A-Za-z]:" s))
       (not (some #(= ".." %) (str/split s #"/")))))

(defn normalize-label [line]
  (str/lower-case (str/trim (or line ""))))

(defn compute-labels [src-reads]
  (->> src-reads
       (mapcat #(map :text (:lines (effect-result %))))
       (map normalize-label)
       (remove str/blank?)
       (distinct)
       (sort)))

(defn labels-content [labels]
  (if (seq labels)
    (str (str/join "\n" labels) "\n")
    ""))

(defn observed-version [read-result]
  (let [v (:version read-result)]
    (when (and (some? v) (not= absent-version v))
      v)))

(defn parse-wc-count [text target]
  (let [line (first (str/split-lines (or text "")))
        tokens (str/split (or line "") #"\s+")
        count-token (first (filter #(re-matches #"\d+" %) tokens))]
    (if (some? count-token)
      (Long/parseLong count-token)
      (fail (str "could not parse wc output for " (pr-str target) ": " (pr-str text))))))

(defn verify-exec [entry target expected-count]
  (check-error entry "verification command")
  (let [r (effect-result entry)
        status (:status r)
        exit-code (:exit_code r)
        stdout (:stdout r)
        stderr (:stderr r)
        text (:text stdout)]
    (when-not (= "exited" status)
      (fail (str "verification command did not exit normally: status=" (pr-str status)
                 " reason=" (pr-str (:reason r)))))
    (when-not (= 0 exit-code)
      (fail (str "verification command failed: exit_code=" (pr-str exit-code)
                 " stderr=" (pr-str (:text stderr)))))
    (when-not (true? (:output_complete r))
      (fail "verification output is incomplete"))
    (when-not (false? (:truncated stdout))
      (fail "verification stdout is truncated"))
    (when-not (str/includes? (or text "") target)
      (fail (str "verification output does not mention the target " (pr-str target))))
    (let [verified (parse-wc-count text target)]
      (when-not (= verified expected-count)
        (fail (str "verification mismatch: wc reported " verified
                   " line(s) but " expected-count " label(s) were written")))
      verified)))

(defn split-history [source results]
  (loop [i 0 src []]
    (if (< i (count results))
      (let [entry (nth results i)]
        (if (and (= "read" (:tool entry))
                 (= source (get-in entry [:arguments :path])))
          (recur (inc i) (conj src entry))
          {:src src :rest (subvec results i)}))
      {:src src :rest []})))

(defn check-page-history [src]
  (doseq [e (butlast src)]
    (when-not (true? (:truncated (effect-result e)))
      (fail "unexpected source read history: a non-final page was not truncated"))))

(defn step [{:keys [input results]}]
  (let [input (or input {})
        results (vec (or results []))
        source (:source input)
        target (:target input)]
    (when-not (valid-path? source)
      (fail "source must be a non-blank relative workspace path"))
    (when-not (valid-path? target)
      (fail "target must be a non-blank relative workspace path"))
    (when (= source target)
      (fail "source and target must be different paths"))
    (let [{:keys [src rest]} (split-history source results)
          last-src (when (seq src) (effect-result (peek src)))]
      (doseq [e src]
        (check-error e "source read"))
      (cond
        (empty? src)
        {:type "call" :tool "read" :arguments {:path source :limit page-limit}}

        (true? (:truncated last-src))
        (do (check-page-history src)
            (let [offset (:next-offset last-src)]
              (when-not (and (int? offset) (pos? offset))
                (fail "source read truncated without a continuation offset"))
              {:type "call" :tool "read"
               :arguments {:path source :limit page-limit :offset offset}}))

        :else
        (do (check-page-history src)
            (let [labels (compute-labels src)]
              (cond
                (empty? rest)
                {:type "call" :tool "read" :arguments {:path target :limit page-limit}}

                (= 1 (count rest))
                (let [entry (nth rest 0)]
                  (when-not (and (= "read" (:tool entry))
                                 (= target (get-in entry [:arguments :path])))
                    (fail "unexpected history: expected a read of the target"))
                  (check-error entry "target read")
                  (let [base {:path target :content (labels-content labels)}
                        args (if-some [v (observed-version (effect-result entry))]
                               (assoc base :expected_version v)
                               base)]
                    {:type "call" :tool "write" :arguments args}))

                (= 2 (count rest))
                (let [entry (nth rest 1)]
                  (when-not (= "write" (:tool entry))
                    (fail "unexpected history: expected a write of the target"))
                  (when-not (= target (get-in entry [:arguments :path]))
                    (fail "unexpected history: write went to a different path"))
                  (check-error entry "target write")
                  {:type "call" :tool "exec"
                   :arguments {:argv ["/usr/bin/wc" "-l" target]}})

                (= 3 (count rest))
                (let [entry (nth rest 2)]
                  (when-not (= "exec" (:tool entry))
                    (fail "unexpected history: expected the verification command"))
                  (let [verified (verify-exec entry target (count labels))]
                    {:type "done"
                     :output {:labels labels
                              :count (count labels)
                              :target target
                              :verified_lines verified}}))

                :else
                (fail "unexpected history: too many completed effects"))))))))
