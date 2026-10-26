(ns plugin
  (:require [clojure.string :as str]))

(def ^:private ansi-sgr-re
  "ANSI SGR color escape sequence, e.g. ESC[0m or ESC[1;32m."
  #"\u001B\[[0-9;:]*m")

(def ^:private ran-re
  "First half of a clojure.test summary: Ran N tests containing M assertions."
  #"Ran\s+(\d+)\s+tests?\s+containing\s+(\d+)\s+assertions?\s*\.")

(def ^:private counts-re
  "Second half of a clojure.test summary: K failures, L errors."
  #"(\d+)\s+failures?,\s+(\d+)\s+errors?\s*\.")

(defn- to-string [v]
  (if (string? v) v (str v)))

(defn- to-long [v]
  (cond
    (number? v) (long v)
    (string? v) (try (Long/parseLong ^String v)
                     (catch NumberFormatException _ 0))
    :else 0))

(defn- to-bool [v]
  (if (boolean? v) v false))

(defn- parse-count [s]
  (try
    (Long/parseLong ^String s)
    (catch NumberFormatException _
      Long/MAX_VALUE)))

(defn- clean
  "Strip ANSI SGR color codes and normalize CRLF or stray CR to LF."
  [s]
  (str/replace
   (str/replace (to-string s) ansi-sgr-re "")
   #"\r\n?" "\n"))

(defn- all-matches
  "All matches of re in s as {:start int, :groups [a b]} maps."
  [re s]
  (let [m (re-matcher re s)]
    ((fn step [acc]
       (if (.find m)
         (step (conj acc {:start  (.start m)
                          :groups [(parse-count (.group m 1))
                                   (parse-count (.group m 2))]}))
         (vec acc)))
     [])))

(defn- last-pair
  "Fold the ordered summary events and return the last complete pair
   [tests assertions failures errors]; nil when no complete pair exists.
   A counts event completes a pair only after a pending Ran event, so a
   counts line alone never counts as a summary."
  [s]
  (let [events (sort-by :start
                        (concat (map #(assoc % :kind :ran) (all-matches ran-re s))
                                (map #(assoc % :kind :counts) (all-matches counts-re s))))
        step (fn [[pending best] ev]
               (if (= :ran (:kind ev))
                 [(:groups ev) best]
                 (if (nil? pending)
                   [pending best]
                   [nil (into pending (:groups ev))])))]
    (second (reduce step [nil nil] events))))

(defn invoke
  "Summarize captured clojure.test output per the tool contract."
  [input]
  (let [complete (to-bool (get input :complete))
        exit-code (to-long (get input :exit_code))
        pair (last-pair (clean (str (to-string (get input :stdout))
                                    (to-string (get input :stderr)))))
        [tests assertions failures errors] (if (some? pair) pair [-1 -1 -1 -1])
        status (cond
                 (not complete) "unknown"
                 (not (zero? exit-code)) "failed"
                 (and (some? pair) (or (pos? failures) (pos? errors))) "failed"
                 (and (some? pair) (pos? tests)) "passed"
                 :else "unknown")]
    {:status status
     :tests tests
     :assertions assertions
     :failures failures
     :errors errors
     :summary_seen (some? pair)}))
