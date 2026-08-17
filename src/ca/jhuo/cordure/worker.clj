(ns ca.jhuo.cordure.worker
  "Minimal EDN stdin/stdout bridge intended to run inside an OS sandbox."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.sandbox :as sandbox]
            [clojure.edn :as edn]))

(defn -main [& _]
  (doseq [line (line-seq (java.io.BufferedReader. *in*))]
    (try
      (let [{:keys [form bindings timeout-ms catalog-runtime]}
            (edn/read-string line)
            result (sandbox/eval-form form bindings (or timeout-ms 1000)
                                      catalog-runtime)]
        (canonical/assert-edn! result :sandbox-worker-result)
        (prn {:status :ok :result result}))
      (catch Exception error
        (prn {:status :error :error {:message (.getMessage error)
                                    :data (ex-data error)}})))
    (flush)))
