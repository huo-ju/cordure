(require '[ca.jhuo.harness.chat-completions :as chat]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.streaming :as streaming]
         '[clojure.data.json :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(let [root (first *command-line-args*)
      raw (slurp (io/file root "response.sse"))
      _ (assert (str/ends-with? (str/trim raw) "data: [DONE]"))
      add-terminator? (not (str/ends-with? raw "\n\n"))
      framed (if add-terminator? (str raw "\n") raw)
      assembled (with-open [input (java.io.ByteArrayInputStream. (files/utf8 framed))]
                  (streaming/read-response! input {:wire-bytes 67108864 :output-bytes 8388608} 8 nil))
      decoded (chat/decode-response (json/write-str assembled))
      expected (schema/read-json (slurp (io/file root "expected.json")))
      independent (schema/read-json (slurp (io/file root "result.json")))
      call (first (:calls decoded))
      _ (assert (= :tool-calls (:type decoded)))
      _ (assert (= 1 (count (:calls decoded))))
      _ (assert (= "plugin_manager" (:tool call)))
      _ (assert (= (get-in independent [:calls (keyword "0") :arguments]) (:arguments call)))
      trace-tools (mapv #(mapv :tool (:effects %)) (get-in call [:arguments :manifest :examples]))
      expected-tools (mapv #(mapv :tool (:effects %)) (get-in expected [:manifest :examples]))
      report {:kind :host-sse-decoder-verification
              :matches-expected? (= expected (:arguments call))
              :matches-independent-parser? true :function-executed? false
              :sse-replay-terminator-appended? add-terminator?
              :trace-tools trace-tools :tool-fields-match? (= expected-tools trace-tools)
              :usage (get-in decoded [:provider/metadata :usage])}]
  (files/write-new! (.toPath (io/file root "host-decoder.edn")) (files/encode report))
  (prn report))
