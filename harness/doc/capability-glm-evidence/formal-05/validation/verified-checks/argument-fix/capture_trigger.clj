(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.coding :as coding]
         '[ca.jhuo.harness.coding-tools-integration-test :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.store :as store]
         '[ca.jhuo.harness.support :refer [temp-dir]]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager]
        '[java.time Instant])

(let [[cohort-directory mode output] *command-line-args*
      database (str cohort-directory "/checker-lifecycle/3/store/harness.sqlite")
      events (with-open [connection (DriverManager/getConnection (str "jdbc:sqlite:file:" database "?mode=ro"))
                         statement (.prepareStatement connection "SELECT data FROM events WHERE session_id='task' AND seq IN (53,54) ORDER BY seq")
                         result (.executeQuery statement)]
               (loop [found []]
                 (if (.next result) (recur (conj found (files/decode (.getString result 1)))) found)))
      [requested observed] events
      argv (get-in requested [:command :arguments :argv])
      expected-argv ["sh" "-c" (str "python3 -c \"print(len('''$(cat /dev/null)'''))\" 2>/dev/null; A=$(python3 - <<'PY'\n"
                                    "print('x'*5000)\nPY\n); echo ${#A}")]
      _ (assert (= expected-argv argv) "Only the reviewed harmless probe may be replayed")
      _ (assert (= :tool/result (:event/type observed)))
      _ (assert (= "0\n\n" (get-in observed [:result :stdout :text])))
      root (temp-dir)
      source (cohort/source-manifest "..")]
  (with-open [s (store/open! (temp-dir))]
    (let [c (coding/open! s {:workspace root :coding (coding/configure! root {})})
          result (:value (fixture/invoke! (fixture/bundle c) s "exec" {:argv argv} "argv-trigger-recheck"))
          expected (case mode "original" "0\n\n" "fixed" "0\n5000\n")
          evidence {:at (str (Instant/now)) :mode mode :case "checker-lifecycle" :repetition 3
                    :source-files (count source) :source-sha256 (files/digest source)
                    :request-event-seq 53 :request-event-sha256 (files/digest requested)
                    :result-event-seq 54 :result-event-sha256 (files/digest observed)
                    :argv argv :original-result (select-keys (:result observed) [:status :exit_code :stdout :stderr])
                    :probe-result (select-keys result [:status :exit_code :stdout :stderr])
                    :expected-stdout expected :fresh-isolated-workspace true :model-calls 0
                    :live-cohort-changed false}]
      (assert (= "exited" (:status result)))
      (assert (= 0 (:exit_code result)))
      (assert (= expected (get-in result [:stdout :text])))
      (files/write-new! (files/path output) (str (json/write-str evidence :escape-slash false) "\n"))
      (println (json/write-str evidence :escape-slash false)))))
(shutdown-agents)
