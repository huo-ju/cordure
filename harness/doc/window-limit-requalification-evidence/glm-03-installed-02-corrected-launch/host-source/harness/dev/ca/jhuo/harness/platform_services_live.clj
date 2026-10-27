(ns ca.jhuo.harness.platform-services-live
  "Real-provider composition of services, background commands and child agents."
  (:refer-clojure :exclude [run!])
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jobs :as jobs]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.subagents :as subagents]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]
           [java.time Instant]))

(def task
  (str "Use the platform tools to complete this workflow. First inspect the configured services and job/agent profiles. "
       "Start the service named fixture, inspect its tools, and call echo with {value:17}. "
       "Start the approved command profile checksum as job_id checksum to compute input.txt's SHA-256 in the background. "
       "Start the summarizer child-agent profile as job_id child-sum. Tell the child to read input.txt, count its integer rows, "
       "sum them, and write summary.txt containing exactly rows=N followed by LF, sum=S followed by LF, using the actual counts. "
       "Wait for both jobs using job_manager, inspect the checksum stdout and the child's sealed summary.txt artifact, "
       "then report the service result, row count, sum and checksum. "
       "Do not call exec, write or edit directly in the parent. Do not rewrite input.txt. "
       "Use the child agent's artifact rather than computing or fabricating its answer in the parent. "
       "Retain job IDs when querying; do not create replacement jobs or retry uncertain effects automatically. "
       "There is no model-request, candidate, task-time or model-time budget; execution containment remains enabled."))

(defn- path [root relative] (.resolve (files/path root) relative))
(defn- read-data [file] (files/decode (files/read-bounded (files/path file) 67108864)))
(defn- write-data! [root name value] (files/write-new! (path root name) (files/encode value)))
(defn- emit! [value] (prn (assoc value :at (str (Instant/now)))) (flush))

(defn prepare! [root repository configuration]
  (when (Files/exists (files/path root) (make-array LinkOption 0))
    (throw (ex-info "Real-provider acceptance requires a fresh directory" {:error/type :acceptance/existing})))
  (let [root (.toRealPath (files/mkdirs! root) (make-array LinkOption 0))
        repository (.toRealPath (files/path repository) (make-array LinkOption 0))
        workspace (files/mkdirs! (path root "workspace")) service (files/mkdirs! (path root "service"))
        provider (assoc (:provider (read-data configuration)) :stream true)
        _ (when (contains? provider :max-tokens)
            (throw (ex-info "Live protocol does not set max_tokens" {:error/type :acceptance/budget})))
        config {:directory (str (path root "store")) :workspace (str workspace)
                :provider provider :coding {} :effects {:allow-tools ["read" "write"]}
                :context {:trigger-bytes 65536 :recent-bytes 16384 :summary-bytes 4096 :summary-input-bytes 16384}
                :platform
                {:services {:declarations [{:id "fixture" :type "mcp"
                                            :spec {:transport "stdio" :directory (str service)
                                                   :argv ["/usr/bin/python3"
                                                          (str (path repository "harness/integration/fixtures/mcp_server.py"))
                                                          (str service)]}}]
                            :grants {"fixture" {:tools ["echo"]}}}
                 :jobs {:max-running 2 :max-queued 4
                        :profiles {"checksum" {:argv ["/usr/bin/sha256sum" "input.txt"]}}}
                 :agents {:profiles {"summarizer" {:instructions "Read input.txt, count and sum its integer rows, and write the requested summary.txt."
                                                   :input-paths ["input.txt"] :output-paths ["summary.txt"]
                                                   :coding? true :effects ["read" "write"]}}}}}
        sources (vec (mapcat (fn [relative]
                              (map #(update % :path (fn [p] (str relative "/" p)))
                                   (fixture/manifest (path repository relative))))
                            ["harness/src" "harness/resources" "harness/test" "harness/integration" "harness/dev/ca"
                             "cordure/src" "cordure/test"]))
        sources (into sources (map (fn [relative] {:path relative :sha256 (files/sha256-file (path repository relative))
                                                  :bytes (Files/size (path repository relative))})
                                  ["harness/deps.edn" "cordure/deps.edn"]))]
    (files/write-new! (path workspace "input.txt") "7\n11\n23\n")
    (write-data! root "config.edn" config)
    (write-data! root "protocol.edn" {:format 1 :kind :services-real-model :prepared-at (str (Instant/now))
                                     :repository (str repository) :sources sources :config config
                                     :host-build-id (app/host-build-id "openai-compatible-v1")
                                     :limits subagents/unbounded-budgets :task task
                                     :expected {:echo 17 :rows 3 :sum 41 :input-sha256 (files/sha256 "7\n11\n23\n")}})
    (fixture/copy-files! repository (path root "host-source") sources)
    (emit! {:stage :prepare :source-files (count sources) :directory (str root)})))

(defn- verify-sources! [root]
  (let [{:keys [repository sources host-build-id]} (read-data (path root "protocol.edn"))]
    (when-not (and (= host-build-id (app/host-build-id "openai-compatible-v1"))
                   (every? #(= (:sha256 %) (files/sha256-file (path repository (:path %)))) sources))
      (throw (ex-info "Live source baseline changed" {:error/type :acceptance/source})))))

(defn run! [root]
  (verify-sources! root)
  (let [host (app/open! (read-data (path root "config.edn")))]
    (try
      (let [result (app/run-task! host "parent" task
                                 {:limits subagents/unbounded-budgets
                                  :on-event #(when (#{:model/requested :model/result :tool/requested :tool/result :turn/end} (:event/type %))
                                               (emit! (select-keys % [:event/type :request/id :tool :status :reason :purpose])))})]
        (write-data! root "parent-result.edn" (select-keys result [:status :reason :reply]))
        (emit! {:stage :run :status (:status result) :reason (:reason result)}))
      (finally (app/close! host)))))

(defn- service-requests [root]
  (let [file (path root "service/requests.jsonl")]
    (if (Files/isRegularFile file (make-array LinkOption 0))
      (mapv schema/read-json (str/split-lines (slurp (str file)))) [])))

(defn- read-facts [root]
  (with-open [s (store/open-records! (path root "store"))]
    (let [runtime {:store s :root (path root "store/background-jobs")}
          job-list (:jobs (jobs/list-jobs runtime "parent"))
          by-id (into {} (map (fn [job] [(:job/id job) (jobs/get-job runtime (:job/id job) "parent")]) job-list))
          child (get by-id "child-sum")
          child-facts (when-let [directory (get-in child [:result :store])]
                        (with-open [child-store (store/open-records! directory)]
                          (store/events child-store (get-in child [:result :session/id]))))]
      {:events (store/events s "parent") :jobs by-id :child-events child-facts
       :checksum-output (when (get by-id "checksum") (jobs/output! runtime "checksum" "parent" "stdout" 1 100))
       :child-artifact (when (= "completed" (:status child))
                         (try (jobs/artifact! runtime "child-sum" "parent" "summary.txt" 1 100 nil)
                              (catch Exception e {:error (:error/type (ex-data e))})))
       :service-requests (service-requests root)})))

(defn- event-summary [events]
  (let [requested (filter #(= :model/requested (:event/type %)) events)
        results (filter #(= :model/result (:event/type %)) events)]
    {:events (count events) :model-requests (count requested) :model-results (count results)
     :request-bodies-present? (every? #(map? (get-in % [:command :provider/request :body])) requested)
     :requested-max-tokens? (boolean (some #(contains? (get-in % [:command :provider/request :body]) :max_tokens) requested))
     :provider-usage (mapv #(get-in % [:response :provider/metadata :usage]) results)
     :turn-limits (mapv :limits (filter #(= :turn/start (:event/type %)) events))}))

(defn verify! [root]
  (verify-sources! root)
  (let [before (read-facts root)
        host (app/open! (read-data (path root "config.edn")))]
    (app/close! host)
    (let [facts (read-facts root) parent (:events facts) child (:child-events facts)
          calls (map :command (filter #(= :tool/requested (:event/type %)) parent))
          expected (:expected (read-data (path root "protocol.edn")))
          summaries (mapv event-summary [parent child])
          output (mapv :text (get-in facts [:child-artifact :lines]))
          checks {:parent-completed (= :completed (:status (read-data (path root "parent-result.edn"))))
                  :required-tools (every? (set (map :tool calls)) ["service_manager" "service_call" "job_manager" "agent_start"])
                  :parent-no-direct-effects (not-any? #(#{"write" "edit" "exec"} (:tool %)) calls)
                  :service-exactly-once (= 1 (count (filter #(= "echo" (:tool %)) (:service-requests facts))))
                  :service-result (boolean (some #(and (= :tool/result (:event/type %)) (= "service_call" (:tool %))
                                                       (= 17 (get-in % [:result :result :value :structuredContent :value]))) parent))
                  :command-completed (= "completed" (get-in facts [:jobs "checksum" :status]))
                  :checksum (= (str (:input-sha256 expected) "  input.txt") (get-in facts [:checksum-output :lines 0 :text]))
                  :child-completed (= "completed" (get-in facts [:jobs "child-sum" :status]))
                  :real-child-model (pos? (count (filter #(= :model/requested (:event/type %)) child)))
                  :artifact (= ["rows=3" "sum=41"] output)
                  :artifact-read-by-parent (boolean (some #(and (= "job_manager" (:tool %)) (= "artifact" (get-in % [:arguments :action]))) calls))
                  :input-unchanged (= (:input-sha256 expected) (files/sha256-file (path root "workspace/input.txt")))
                  :parent-output-isolated (not (Files/exists (path root "workspace/summary.txt") (make-array LinkOption 0)))
                  :unbounded-model-budgets (every? #(= subagents/unbounded-budgets (select-keys % subagents/budget-keys))
                                                   (mapcat :turn-limits summaries))
                  :no-max-tokens (every? #(and (:request-bodies-present? %) (not (:requested-max-tokens? %))) summaries)
                  :reopen-no-execution (= before facts)}
          result {:format 1 :checks checks :accepted? (every? true? (vals checks))
                  :parent (event-summary parent) :child (event-summary child)
                  :jobs (:jobs facts) :checksum-output (:checksum-output facts) :child-artifact (:child-artifact facts)}]
      (write-data! root "verification.edn" result)
      (emit! {:stage :verify :accepted? (:accepted? result) :checks checks})
      result)))

(defn -main [mode root & args]
  (try
    (let [result (case mode
                   "prepare" (apply prepare! root args)
                   "run" (run! root)
                   "verify" (verify! root)
                   (throw (ex-info "Use prepare, run or verify" {:error/type :acceptance/mode})))]
      (shutdown-agents)
      (System/exit (if (and (= mode "verify") (not (:accepted? result))) 2 0)))
    (catch Throwable e
      (emit! {:stage mode :error (or (:error/type (ex-data e)) :acceptance/failed)})
      (.printStackTrace e System/err)
      (shutdown-agents)
      (System/exit 1))))
