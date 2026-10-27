(ns ca.jhuo.harness.jsonrpc
  "JSON-RPC 2.0 envelopes and bounded UTF-8 newline framing."
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.schema :as schema]
            [clojure.data.json :as json])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets CodingErrorAction CharacterCodingException]))

(def max-frame-bytes 16777216)

(defn rpc-error [code message & [data]]
  (ex-info message (cond-> {:error/type :rpc/error :rpc/code code} data (assoc :rpc/data data))))

(defn response [id result] {:jsonrpc "2.0" :id id :result result})
(defn error-response [id code message & [data]]
  {:jsonrpc "2.0" :id id
   :error (cond-> {:code code :message message} data (assoc :data data))})
(defn notification [method params] {:jsonrpc "2.0" :method method :params params})

(defn read-frame!
  "Return nil at EOF. A bad/oversized frame is consumed through its newline."
  [^InputStream input limit]
  (let [buffer (ByteArrayOutputStream.)]
    (loop [size 0]
      (let [b (.read input)]
        (if (or (= -1 b) (= 10 b))
          (cond
            (and (= -1 b) (zero? size)) nil
            (> size limit) {:error (rpc-error -32700 "JSON frame exceeds byte limit")}
            :else
            (try
              (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                              (.onMalformedInput CodingErrorAction/REPORT)
                              (.onUnmappableCharacter CodingErrorAction/REPORT))
                    text (str (.decode decoder (ByteBuffer/wrap (.toByteArray buffer))))]
                {:value (schema/read-json text)})
              (catch CharacterCodingException _ {:error (rpc-error -32700 "Invalid UTF-8 JSON")})
              (catch Exception _ {:error (rpc-error -32700 "Parse error")})))
          (do
            (when (< size limit) (.write buffer b))
            (recur (inc size))))))))

(defn encode-frame [value]
  (let [text (json/write-str (schema/json-value value))
        bytes (files/utf8 (str text "\n"))]
    (when (> (dec (alength bytes)) max-frame-bytes)
      (throw (rpc-error -32003 "Response exceeds frame limit; request a smaller page")))
    bytes))

(defn request! [value]
  (when-not (and (map? value) (= "2.0" (:jsonrpc value)) (string? (:method value))
                 (or (not (contains? value :id)) (nil? (:id value))
                     (string? (:id value)) (number? (:id value)))
                 (or (not (contains? value :params)) (map? (:params value)) (vector? (:params value)))
                 (not (contains? value :result)) (not (contains? value :error)))
    (throw (rpc-error -32600 "Invalid Request")))
  value)

(defn exception-response [id error]
  (let [data (ex-data error)]
    (if-let [code (:rpc/code data)]
      (error-response id code (ex-message error) (:rpc/data data))
      (error-response id -32000 "Host operation failed"
                      {:code (or (:error/type data) :host/failed)}))))
