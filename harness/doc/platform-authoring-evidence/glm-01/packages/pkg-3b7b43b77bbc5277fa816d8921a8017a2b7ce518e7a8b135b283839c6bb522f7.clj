(ns plugin
  (:require [clojure.string :as str]))

(def MAX-READS 8)
(def READ-LIMIT 1000)

(defn fail [stage message]
  (throw (ex-info message {:stage stage})))

(defn result-value [rec]
  (if (contains? rec :result) (:result rec) rec))

(defn unwrap [rec stage]
  (let [v (result-value rec)]
    (when (:error v)
      (fail stage (str stage " failed: " (pr-str (:error v)))))
    v))

(defn line-texts [read-result]
  (mapv :text (get read-result :lines [])))

(defn first-int [s]
  (when (string? s)
    (when-let [m (re-find #"\d+" (str/trim s))]
      (try
        (Long/parseLong m)
        (catch Exception _ nil)))))

(defn sorted-labels [texts]
  (->> texts
       (map str/trim)
       (map str/lower-case)
       (remove str/blank?)
       distinct
       sort
       vec))

(defn labels-content [labels]
  (if (seq labels)
    (str (str/join "\n" labels) "\n")
    ""))

(defn read-call [path offset]
  {:type "call"
   :tool "read"
   :arguments {:path path :limit READ-LIMIT :offset offset}})

(defn validate-input [input]
  (let [source (:source input)
        target (:target input)]
    (when-not (string? source)
      (fail "validate-input" "source must be a string"))
    (when-not (string? target)
      (fail "validate-input" "target must be a string"))
    (when (str/blank? source)
      (fail "validate-input" "source must be non-empty"))
    (when (str/blank? target)
      (fail "validate-input" "target must be non-empty"))
    (when (= source target)
      (fail "validate-input" "source and target must be different paths"))
    (read-call source 1)))

(defn source-read? [source rec]
  (and (= (:tool rec) "read")
       (= (get-in rec [:arguments :path]) source)))

(defn target-read? [target rec]
  (and (= (:tool rec) "read")
       (= (get-in rec [:arguments :path]) target)))

(defn verify-exec [exec-result labels target]
  (when-not (:output_complete exec-result)
    (fail "exec-verify" "exec output incomplete"))
  (let [st (:status exec-result)
        accepted-statuses #{"completed" "exited"}]
    (when (and (some? st) (not (contains? accepted-statuses st)))
      (fail "exec-verify" (str "exec status " (pr-str st)))))
  (let [code (:exit_code exec-result)]
    (when (or (nil? code) (not= code 0))
      (fail "exec-verify" (str "exec exit code " (pr-str code)))))
  (let [out (:stdout exec-result)]
    (when (or (not (map? out)) (:truncated out))
      (fail "exec-verify" "exec stdout missing or truncated")))
  (let [errout (:stderr exec-result)]
    (when (and (map? errout) (:truncated errout))
      (fail "exec-verify" "exec stderr truncated")))
  (let [verified (first-int (:text (:stdout exec-result)))
        n (count labels)]
    (when (nil? verified)
      (fail "exec-verify"
            (str "no line count in wc output " (pr-str (:text (:stdout exec-result))))))
    (when (not= verified n)
      (fail "exec-verify"
            (str "wc counted " verified " lines but " n " labels were written")))
    {:type "done"
     :output {:labels labels
              :count n
              :target target
              :verified_lines verified}}))

(defn step [{:keys [input results]}]
  (if (empty? results)
    (validate-input input)
    (let [source (:source input)
          target (:target input)
          src-reads (vec (take-while #(source-read? source %) results))
          n-src (count src-reads)]
      (when (zero? n-src)
        (fail "history" "first effect must be a read of the source"))
      (doseq [rec src-reads]
        (unwrap rec "read-source"))
      (let [rest-results (vec (drop n-src results))]
        (cond
          (empty? rest-results)
          (let [last-rec (peek src-reads)
                last-r (result-value last-rec)]
            (if (:truncated last-r)
              (if (>= n-src MAX-READS)
                (fail "read-source"
                      (str "source still truncated after " n-src " reads"))
                (let [prev-offset (get-in last-rec [:arguments :offset] 1)]
                  (read-call source
                             (or (:next-offset last-r)
                                 (+ prev-offset (count (line-texts last-r)))))))
              (read-call target 1)))

          (and (= (count rest-results) 1)
               (target-read? target (first rest-results)))
          (let [tr (unwrap (first rest-results) "read-target")
                labels (sorted-labels
                        (mapcat line-texts (map result-value src-reads)))
                version (:version tr)
                args (cond-> {:path target :content (labels-content labels)}
                       (and (string? version) (seq version))
                       (assoc :expected_version version))]
            {:type "call"
             :tool "write"
             :arguments args})

          (and (= (count rest-results) 2)
               (target-read? target (first rest-results))
               (= (:tool (second rest-results)) "write"))
          (do
            (unwrap (second rest-results) "write")
            {:type "call"
             :tool "exec"
             :arguments {:argv ["/usr/bin/wc" "-l" target]}})

          (and (= (count rest-results) 3)
               (target-read? target (first rest-results))
               (= (:tool (second rest-results)) "write")
               (= (:tool (nth rest-results 2)) "exec"))
          (let [exec-result (unwrap (nth rest-results 2) "exec-verify")
                labels (sorted-labels
                        (mapcat line-texts (map result-value src-reads)))]
            (verify-exec exec-result labels target))

          :else
          (fail "history" "unexpected effect history"))))))
