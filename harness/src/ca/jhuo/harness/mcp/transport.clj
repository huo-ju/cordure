(ns ca.jhuo.harness.mcp.transport
  "Shared MCP wire validation, credential redaction and request deadlines."
  (:require [ca.jhuo.harness.schema :as schema]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def protocol-version "2025-11-25")

(defn fail! [code & [data]]
  (throw (ex-info "MCP operation failed" (merge {:error/type code} data))))
(defn safe-header? [s] (and (string? s) (<= (count s) 8192) (not (re-find #"[\x00-\x1f\x7f]" s))))
(defn daemon [name f] (doto (Thread. ^Runnable f name) (.setDaemon true) (.start)))

(defn secret! [credential env]
  (let [value (credential env)]
    (when-not (and (string? value) (seq value) (<= (count value) 8192)
                   (not (str/includes? value "\u0000")))
      (fail! :mcp/credential-unavailable))
    value))

(defn redact [value secrets]
  (walk/postwalk
   (fn [x]
     (let [replace-text #(reduce (fn [text secret] (str/replace text secret "[REDACTED]")) % secrets)]
       (cond (string? x) (replace-text x)
             (keyword? x) (keyword (replace-text (schema/json-value x)))
             :else x))) value))

(defn context [config supplied]
  (let [deadline (+ (System/currentTimeMillis) (:timeout-ms config))]
    (assoc supplied :deadline-ms (min deadline (or (:deadline-ms supplied) Long/MAX_VALUE)))))

(defn response! [message id]
  (when-not (and (map? message) (= "2.0" (:jsonrpc message)) (= id (:id message))
                 (not (contains? message :method))
                 (not= (contains? message :error) (contains? message :result)))
    (fail! :mcp/protocol))
  (if (contains? message :error)
    (let [error (:error message)]
      (when-not (and (map? error) (integer? (:code error)) (string? (:message error)))
        (fail! :mcp/protocol))
      ;; Remote error text is untrusted; retain the code without logging secrets.
      (fail! :mcp/remote-error {:remote-code (:code error)}))
    (:result message)))

(defn notice! [changed? message notify!]
  (when (= "notifications/tools/list_changed" (:method message)) (reset! changed? true))
  (when (and notify! (#{"notifications/progress" "notifications/message"} (:method message)))
    (try (notify! (select-keys message [:method :params])) (catch Exception _ nil))))

