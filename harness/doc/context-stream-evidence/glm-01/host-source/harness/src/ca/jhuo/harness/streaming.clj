(ns ca.jhuo.harness.streaming
  "Bounded SSE decoding and pure Chat Completions delta assembly."
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.schema :as schema]
            [clojure.string :as str])
  (:import [java.io BufferedReader InputStream InputStreamReader]
           [java.nio.charset CodingErrorAction StandardCharsets]))

(def initial-state {:message {:content []} :calls (sorted-map) :metadata {} :finish-reason nil :chunks 0 :text-bytes 0})

(defn- invalid! []
  (throw (ex-info "Invalid streamed model response" {:error/type :model/invalid-response})))

(defn- append-text [value fragment]
  (if (nil? fragment) value
      (if (string? fragment) (conj (or value []) fragment) (invalid!))))

(defn add-chunk [state chunk max-calls]
  (when-not (and (map? chunk) (vector? (:choices chunk))) (invalid!))
  (let [choices (:choices chunk)
        _ (when (or (> (count choices) 1) (some #(not= 0 (:index %)) choices)) (invalid!))
        choice (first choices) delta (:delta choice)
        _ (when (and choice (not (map? delta))) (invalid!))
        _ (when (and (:finish-reason state) (seq choices)) (invalid!))
        _ (when (and (:role delta) (not= "assistant" (:role delta))) (invalid!))
        state (reduce (fn [s key]
                        (if (contains? delta key) (update-in s [:message key] append-text (get delta key)) s))
                      state [:content :reasoning_content :reasoning])
        state (reduce
               (fn [s call]
                 (let [index (:index call)]
                   (when-not (and (integer? index) (<= 0 index) (< index max-calls)
                                  (or (nil? (:type call)) (= "function" (:type call)))) (invalid!))
                   (-> s
                       (update-in [:calls index :id] append-text (:id call))
                       (assoc-in [:calls index :type] "function")
                       (update-in [:calls index :function :name] append-text (get-in call [:function :name]))
                       (update-in [:calls index :function :arguments] append-text (get-in call [:function :arguments])))))
               state (:tool_calls delta))
        fragments (concat (keep #(get delta %) [:content :reasoning_content :reasoning])
                          (mapcat (fn [call] [(:id call) (get-in call [:function :name]) (get-in call [:function :arguments])])
                                  (:tool_calls delta)))
        state (update state :text-bytes + (reduce + 0 (map #(alength (files/utf8 %)) (remove nil? fragments))))
        state (update state :metadata merge (select-keys chunk [:id :model :created]))
        state (cond-> state (:usage chunk) (assoc-in [:metadata :usage] (:usage chunk))
                        (:finish_reason choice) (assoc :finish-reason (:finish_reason choice)))]
    (update state :chunks inc)))

(defn response [state]
  (when-not (:finish-reason state)
    (throw (ex-info "Stream ended before a completed choice" {:error/type :model/incomplete})))
  (when (and (= "stop" (:finish-reason state)) (seq (:calls state))) (invalid!))
  (when (and (seq (:calls state)) (not= (range (count (:calls state))) (keys (:calls state)))) (invalid!))
  (let [join-fields (fn [fields] (into {} (map (fn [[k parts]] [k (apply str parts)])) fields))
        calls (mapv #(-> % (update :id (partial apply str)) (update :function join-fields)) (vals (:calls state)))]
   (merge (:metadata state)
         {:choices [{:finish_reason (:finish-reason state)
                     :message (cond-> (join-fields (:message state)) (seq calls) (assoc :tool_calls calls))}]})))

(defn- bounded-input [^InputStream input limit]
  (let [read-count (volatile! 0)
        count! (fn [n]
                 (when (pos? n)
                   (vswap! read-count + n)
                   (when (> @read-count limit)
                     (throw (ex-info "Provider response is too large" {:error/type :model/output-limit})))))]
    (proxy [InputStream] []
      (read
        ([] (let [b (.read input)] (when (not= -1 b) (count! 1)) b))
        ([buffer offset length]
         (let [n (.read input buffer offset (int (min length (max 1 (inc (- limit @read-count))))))]
           (count! n) n)))
      (close [] (.close input)))))

(defn read-response!
  "Read through [DONE], retaining bounded response data. on-delta is observational."
  [input {:keys [wire-bytes output-bytes]} max-calls on-delta]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT) (.onUnmappableCharacter CodingErrorAction/REPORT))]
    (with-open [reader (BufferedReader. (InputStreamReader. (bounded-input input wire-bytes) decoder))]
      (loop [state initial-state data [] first-line? true]
        (let [line (.readLine reader)
              line (if (and first-line? line (str/starts-with? line "\uFEFF")) (subs line 1) line)]
          (cond
            (nil? line) (throw (ex-info "Stream closed without [DONE]" {:error/type :model/incomplete}))
            (empty? line)
            (if (empty? data)
              (recur state [] false)
              (let [text (str/join "\n" data)]
                (if (= "[DONE]" (str/trim text))
                  (response state)
                  (let [chunk (try (schema/read-json text) (catch Exception _ (invalid!)))
                        next (add-chunk state chunk max-calls)
                        delta (get-in chunk [:choices 0 :delta])]
                    (when (> (:text-bytes next) output-bytes)
                      (throw (ex-info "Provider response is too large" {:error/type :model/output-limit})))
                    (when (and on-delta (seq delta)) (on-delta delta))
                    (recur next [] false)))))
            (or (= line "data") (str/starts-with? line "data:"))
            (let [value (if (= line "data") "" (subs line 5))
                  value (if (str/starts-with? value " ") (subs value 1) value)]
              (recur state (conj data value) false))
            :else (recur state data false)))))))
