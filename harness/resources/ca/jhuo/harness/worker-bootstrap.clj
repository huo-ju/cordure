;; This file is copied into the immutable worker runtime. It is never loaded
;; into the host. stdout is a single untrusted JSON response; logs use stderr.
(require '[clojure.data.json :as json])
(let [read-json json/read-str
      write-json json/write-str
      output (java.io.OutputStreamWriter. System/out java.nio.charset.StandardCharsets/UTF_8)
      request (read-json (slurp *in*) :key-fn keyword)
      request-id (:request-id request)
      phase (volatile! "load")
      bounded (fn [s limit] (let [s (str (or s ""))] (subs s 0 (min limit (count s)))))
      explain (fn [error]
                {:phase @phase
                 :causes
                 (loop [error error causes []]
                   (if (and error (< (count causes) 3))
                     (let [data (ex-data error)
                           cause (cond-> {:class (bounded (.getName (class error)) 200)
                                          :message (bounded (.getMessage error) 768)}
                                   (nat-int? (:clojure.error/line data))
                                   (assoc :line (:clojure.error/line data))
                                   (nat-int? (:clojure.error/column data))
                                   (assoc :column (:clojure.error/column data)))]
                       (recur (.getCause error) (conj causes cause)))
                     causes))})
      response
      (try
        (let [value (binding [*out* *err* *read-eval* false]
                      (load-file "/package/plugin.clj")
                      (let [entry-name (case (:entry request)
                                         "plugin/check" 'check
                                         "plugin/invoke" 'invoke
                                         "plugin/step" 'step
                                         (throw (ex-info "Unsupported worker entry" {})))
                            entry (ns-resolve 'plugin entry-name)]
                        (when-not (and entry (ifn? @entry))
                          (throw (ex-info (str "Missing " (:entry request)) {})))
                        (if (:check-source request)
                          {:entry (:entry request) :loaded true}
                          (do
                            (vreset! phase "invoke")
                            (entry (reduce (fn [input path]
                                             (update-in input (mapv keyword path)
                                                        #(if (string? %) (keyword %) %)))
                                           (:input request) (:keyword-values request)))))))]
          {:protocol 1 :request-id request-id :status "ok" :value value})
        (catch Throwable error
          ;; Diagnostic text is bounded untrusted data. Only the host can
          ;; classify acceptance; no stack trace or exception object crosses.
          {:protocol 1 :request-id request-id :status "error" :error "candidate-exception"
           :diagnostic (explain error)}))]
  (.write output ^String (write-json response))
  (.flush output))
