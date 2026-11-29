(ns ca.jhuo.harness.text-page
  "Bounded, lossless Unicode text pages for human inspection."
  (:require [ca.jhuo.harness.files :as files]))

(defn page [^String text offset limit expected-sha256]
  (when-not (and (integer? offset) (<= 0 offset Integer/MAX_VALUE)
                 (integer? limit) (<= 1 limit 16384)
                 (or (nil? expected-sha256)
                     (and (string? expected-sha256) (re-matches #"[0-9a-f]{64}" expected-sha256))))
    (throw (ex-info "Invalid text page" {:error/type :content/page})))
  (let [total (.codePointCount text 0 (.length text)) digest (files/sha256 text)]
    (when (> offset total) (throw (ex-info "Text offset is outside the content" {:error/type :content/offset})))
    (when (and expected-sha256 (not= digest expected-sha256))
      (throw (ex-info "Content changed; reopen it to read the new version" {:error/type :content/changed})))
    (let [end (min total (+ offset limit))
          start-index (.offsetByCodePoints text 0 (int offset))
          end-index (.offsetByCodePoints text start-index (int (- end offset)))]
      {:text (subs text start-index end-index) :offset offset :total total :sha256 digest
       :next-offset (when (< end total) end)})))
