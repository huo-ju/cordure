(ns plugin
  (:require [clojure.string :as str]))

(def ^:private max-source-pages 28)
(def ^:private wc-argv-prefix ["/usr/bin/wc" "-l"])

(defn- fail
  [msg]
  (throw (ex-info (str msg) {})))

(defn- norm-labels
  [texts]
  (->> texts
       (map #(str/lower-case (str/trim %)))
       (remove #(= "" %))
       distinct
       sort
       vec))

(defn- render-content
  [labels]
  (if (seq labels)
    (str (str/join "\n" labels) "\n")
    ""))

(defn- classify
  [input entry]
  (let [src (:source input)
        tgt (:target input)
        tool (:tool entry)
        args (:arguments entry)]
    (case tool
      "read"
      (let [p (:path args)]
        (cond
          (= p src) :source-read
          (= p tgt) :target-read
          :else (fail (str "unexpected read path: " (pr-str p)))))
      "write"
      (do (when (not= (:path args) tgt)
            (fail "unexpected write path"))
          :write)
      "exec"
      (do (when (not= (vec (:argv args)) (into wc-argv-prefix [tgt]))
            (fail "unexpected exec argv"))
          :exec)
      (fail (str "unexpected effect tool: " (pr-str tool))))))

(defn- page-texts
  [r]
  (let [ls (:lines r)]
    (when-not (vector? ls)
      (fail "malformed read result: lines missing"))
    (mapv (fn [l]
            (let [t (:text l)]
              (when-not (string? t)
                (fail "malformed read result: line text missing"))
              t))
          ls)))

(def ^:private ranks
  {:source-read 0 :target-read 1 :write 2 :exec 3})

(defn- analyze
  [input results]
  (when-not (and (vector? results) (seq results))
    (fail "no effect results to analyze"))
  (when-not (= :source-read (classify input (first results)))
    (fail "effect history must begin with the source read"))
  (loop [i 0
         prev-rank -1
         src-pages 0
         tgt-reads 0
         writes 0
         execs 0
         texts []
         last-offset nil
         tgt-version nil
         write-status nil]
    (if (>= i (count results))
      {:src-pages src-pages :tgt-reads tgt-reads :writes writes :execs execs
       :texts texts :last-offset last-offset
       :tgt-version tgt-version :write-status write-status}
      (let [entry (nth results i)
            r (:result entry)
            _ (when (contains? r :error)
                (fail (str "effect reported an error at step " i)))
            kind (classify input entry)
            rank (get ranks kind)
            _ (when (< rank prev-rank)
                (fail "effect phases out of order"))
            [src-pages tgt-reads writes execs texts last-offset tgt-version write-status]
            (case kind
              :source-read
              (let [texts' (into texts (page-texts r))
                    off (:next-offset r)]
                (when-not (int? off)
                  (fail "source read result missing next-offset"))
                (when (:truncated r)
                  (fail "source read was truncated"))
                (when (> (inc src-pages) max-source-pages)
                  (fail "too many source pages"))
                [(inc src-pages) tgt-reads writes execs texts' off tgt-version write-status])
              :target-read
              (let [v (:version r)]
                (when (pos? tgt-reads) (fail "duplicate target read"))
                (when-not (string? v)
                  (fail "target read result missing version"))
                [src-pages (inc tgt-reads) writes execs texts last-offset v write-status])
              :write
              (do (when (pos? writes) (fail "duplicate write"))
                  [src-pages tgt-reads (inc writes) execs texts last-offset tgt-version (:status r)])
              :exec
              (do (when (pos? execs) (fail "duplicate exec"))
                  [src-pages tgt-reads writes (inc execs) texts last-offset tgt-version write-status]))]
        (recur (inc i) rank src-pages tgt-reads writes execs texts last-offset tgt-version write-status)))))

(defn- verify-wc
  [r tgt]
  (let [so (:stdout r)]
    (when (not= (:exit_code r) 0)
      (fail (str "verification command failed: exit_code=" (:exit_code r))))
    (when (:reason r)
      (fail (str "verification command did not exit normally: reason=" (pr-str (:reason r)))))
    (when-not (:output_complete r)
      (fail "verification command output is incomplete"))
    (when (:recovered r)
      (fail "verification command outcome is unknown (recovered)"))
    (when-not (and (map? so) (string? (:text so)) (not (:truncated so)))
      (fail "verification stdout is missing or truncated"))
    (let [nonblank (remove str/blank? (str/split-lines (:text so)))]
      (when-not (= 1 (count nonblank))
        (fail "verification stdout does not contain exactly one line"))
      (let [line (first nonblank)
            m (re-matches #"\s*(\d+)\s+(.*)" line)]
        (when-not m
          (fail (str "unparseable verification output: " (pr-str line))))
        (let [n (Long/parseLong (nth m 1))
              p (str/trim (nth m 2))]
          (when-not (= p tgt)
            (fail (str "verification reported unexpected path: " (pr-str p))))
          n)))))

(defn step
  [{:keys [input results]}]
  (let [src (:source input)
        tgt (:target input)]
    (when-not (string? src) (fail "source must be a string"))
    (when-not (string? tgt) (fail "target must be a string"))
    (when (str/blank? src) (fail "source path must be nonblank"))
    (when (str/blank? tgt) (fail "target path must be nonblank"))
    (when (str/starts-with? src "/") (fail "source path must be relative"))
    (when (str/starts-with? tgt "/") (fail "target path must be relative"))
    (when (re-find #"(^|/)\.\.(/|$)" src)
      (fail "source path must not escape the workspace"))
    (when (re-find #"(^|/)\.\.(/|$)" tgt)
      (fail "target path must not escape the workspace"))
    (when (= src tgt) (fail "source and target must differ"))
    (if (empty? results)
      {:type "call" :tool "read" :arguments {:path src}}
      (let [{:keys [src-pages tgt-reads writes execs texts last-offset tgt-version write-status]}
            (analyze input results)
            labels (norm-labels texts)]
        (cond
          (and (pos? last-offset) (zero? tgt-reads) (zero? writes) (zero? execs))
          {:type "call" :tool "read" :arguments {:path src :offset last-offset}}
          (and (zero? last-offset) (pos? src-pages) (zero? tgt-reads) (zero? writes) (zero? execs))
          {:type "call" :tool "read" :arguments {:path tgt}}
          (and (zero? last-offset) (= 1 tgt-reads) (zero? writes) (zero? execs))
          {:type "call" :tool "write"
           :arguments {:path tgt
                       :content (render-content labels)
                       :expected_version tgt-version}}
          (and (= 1 tgt-reads) (= 1 writes) (zero? execs))
          (do (when-not (#{"applied" "reconciled"} write-status)
                (fail (str "write did not apply: status=" (pr-str write-status))))
              {:type "call" :tool "exec"
               :arguments {:argv (into wc-argv-prefix [tgt])}})
          (and (= 1 tgt-reads) (= 1 writes) (= 1 execs))
          (let [n (verify-wc (:result (last results)) tgt)]
            (when-not (= n (count labels))
              (fail (str "verified line count " n " does not equal label count " (count labels))))
            {:type "done"
             :output {:labels labels
                      :count (count labels)
                      :target tgt
                      :verified_lines n}})
          :else (fail "unexpected effect history"))))))