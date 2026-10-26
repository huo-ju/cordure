(require '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.capability-cohort :as cohort]
         '[clojure.string :as str]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager])
(let [root (files/path (first *command-line-args*))
      checks
      (mapv
       (fn [repetition]
         (with-open [connection (DriverManager/getConnection
                                 (str "jdbc:sqlite:file:" (.resolve root (str "cli-help/" repetition "/store/harness.sqlite")) "?mode=ro"))
                     statement (.prepareStatement connection "SELECT data FROM events WHERE session_id='task' ORDER BY rowid")
                     result (.executeQuery statement)]
           (let [events (loop [xs []] (if (.next result) (recur (conj xs (files/decode (.getString result 1)))) xs))
                 start (first (filter #(= :turn/start (:event/type %)) events))
                 request (get-in (first (filter #(= :model/requested (:event/type %)) events)) [:command :provider/request])
                 functions (into {} (map #(vector (get-in % [:function :name]) (:function %))) (get-in request [:body :tools]))
                 check {:repetition repetition :url (:url request) :model (get-in request [:body :model])
                        :limits (select-keys (:limits start) [:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms])
                        :deadline-ms (:deadline-ms start)
                        :output-token-cap-present? (contains? (:body request) :max_tokens)
                        :exec-timeout-schema (get-in functions ["exec" :parameters "properties" "timeout_ms"])
                        :exec-description (get-in functions ["exec" :description])
                        :grep-description (get-in functions ["grep" :description])}]
             (assert (= "GLM-5.3-Flash-EXL3" (:model check)))
             (assert (= "http://200.110.0.21:8888/v1/chat/completions" (:url check)))
             (assert (= 4 (count (:limits check))))
             (assert (every? nil? (vals (:limits check))))
             (assert (nil? (:deadline-ms check)))
             (assert (false? (:output-token-cap-present? check)))
             (assert (= 300000 (get-in check [:exec-timeout-schema "maximum"])))
             (assert (str/includes? (:exec-description check) "between 1 and 300000"))
             (assert (str/includes? (:grep-description check) "file or directory"))
             check))) [1 2 3])]
  (cohort/save! root "actual-wire-audit.edn" checks)
  (spit (str (.resolve root "actual-wire-audit.json")) (str (json/write-str checks :escape-slash false) "\n"))
  (prn {:actual-requests-verified (count checks) :tool-constraints-visible true :unlimited-model-budgets true}))
(shutdown-agents)
