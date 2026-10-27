(ns ca.jhuo.harness.session-effects-live
  "Frozen real-provider acceptance for authored workflows and live session controls."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-grader :as grader]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.p2-audit :as audit]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.store :as store]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]
           [java.time Instant]))

(def tool-name "compile_labels")
(def limits {:max-model-requests nil :max-candidates nil :task-timeout-ms nil :model-timeout-ms nil})
(def build-task
  (str "Create and install a persistent effect-tool named compile_labels with plugin-id workflow/labels. "
       "Inspect runtime and authoring, write its Clojure plugin/step source, define matching schemas and author traces, then save, validate and install it. "
       "Input is exactly {source: string, target: string}, relative workspace paths. "
       "Read all lines of the small source file using read. Trim each line, lowercase it, discard blank labels, remove duplicates and sort lexicographically. "
       "Read the target too, then write the sorted labels using its observed version (or absent). "
       "Output file is labels joined with LF and one final LF; for no labels it is empty. Never modify the source. "
       "Verify the output by invoking exec with argv exactly [\"/usr/bin/wc\", \"-l\", target]. Check the exit code and complete output. "
       "Return exactly {labels: array of strings, count: integer, target: string, verified_lines: integer}. "
       "The count and verified_lines must both equal the number of labels; do not fabricate a verification count. "
       "Declare effects read, write and exec. All I/O must run as nested steps of the installed tool, not direct I/O from its worker. "
       "Handle read errors or truncation, write errors, and command failures honestly instead of claiming success. "
       "After installation call compile_labels with source build-input.txt and target labels.txt. "
       "Do not call write, edit or exec directly; use these effects only inside the new tool. "
       "Report the actual output. Do not use ordinary tools to perform its job in place of calling the installed tool. "
       "Independent host checks with other inputs follow. No model-request, candidate, task-time or model-time budget is imposed; execution containment remains enabled."))
(def reuse-task
  (str "This is a fresh JVM. Inspect runtime, then use the already installed compile_labels with source reuse-input.txt and target labels.txt. "
       "Do not save, validate, install, roll back or regenerate packages. All file changes and command verification must happen inside the existing tool. "
       "Report the observed result. If the tool is missing, report failure."))
(def session-tasks
  {:first "Reply exactly INITIAL-318. Do not call tools."
   :steer "Update the current task: reply exactly STEER-742. Do not call tools."
   :follow-up "For this new task reply exactly FOLLOWUP-965. Do not call tools."
   :fork "Reply with only the exact token requested in the last user instruction before this question. Do not call tools."
   :reuse "Recall the exact token you returned in this branch's previous reply. Reply only with that token; do not call tools."})

(def holdouts
  [{:id "duplicates" :text " Zebra \nalpha\nALPHA\n\nbeta\n" :labels ["alpha" "beta" "zebra"]}
   {:id "empty" :text " \n\t\n" :labels []}
   {:id "overwrite" :text "delta\nCHARLIE\n" :labels ["charlie" "delta"] :existing "obsolete\nextra\nrows\n"}
   {:id "spaces" :text "Pear\n apple \nPEAR" :labels ["apple" "pear"] :source "input values.txt" :target "output values.txt"}
   {:id "unicode" :text "λ\nBETA\n λ \n中文\nalpha\n" :labels ["alpha" "beta" "λ" "中文"]}])

(defn- path [root relative] (.resolve (files/path root) relative))
(defn- write! [root relative value] (fixture/write! root relative (files/encode value)))
(defn- read-data [root relative] (files/decode (files/read-bounded (path root relative) 67108864)))
(defn- emit! [value] (prn (assoc value :at (str (Instant/now)))) (flush))
(defn- runner-source [] (slurp (io/resource "ca/jhuo/harness/session_effects_live.clj")))

(defn- source-manifest [repository]
  (vec (mapcat (fn [relative]
                 (map #(update % :path (fn [p] (str relative "/" p))) (fixture/manifest (path repository relative))))
               ["harness/src" "harness/resources" "harness/test" "harness/integration" "harness/dev/ca"
                "cordure/src" "cordure/test"])))

(defn prepare! [directory repository configuration]
  (let [root (.toRealPath (files/mkdirs! directory) (make-array LinkOption 0))
        repository (.toRealPath (files/path repository) (make-array LinkOption 0))
        workspace (files/mkdirs! (path root "workspace"))
        config (read-data "." configuration)
        sources (source-manifest repository)
        host-config {:directory (str (path root "store")) :workspace (str workspace)
                     :provider (assoc (:provider config) :stream true)
                     :coding {} :effects {:allow-tools ["read" "write" "exec"]}
                     :context {:trigger-bytes 65536 :recent-bytes 16384 :summary-bytes 4096 :summary-input-bytes 16384}}
        _ (when-not (= "openai-compatible" (get-in config [:provider :kind]))
            (throw (ex-info "This run requires the configured compatible provider" {:error/type :acceptance/provider})))
        _ (fixture/write! workspace "AGENTS.md"
                          "Keep all *input*.txt files and this instruction file unchanged. Use the installed workflow to create or replace requested output files. Verify line counts with /usr/bin/wc -l.\n")
        _ (fixture/write! workspace "build-input.txt" " Zulu \nalpha\n\n BETA\nAlpha\n")
        _ (fixture/write! workspace "reuse-input.txt" "Kiwi\nAPPLE\n kiwi \nλ\n\n")
        positive (grader/sandbox! workspace [] ["/usr/bin/wc" "-l" "build-input.txt"])
        negative (grader/sandbox! workspace [] ["/usr/bin/wc" "-l" "absent.txt"])
        preflight {:positive positive :negative negative
                   :passed? (and (= :exited (:status positive) (:status negative))
                                  (= 0 (:exit positive)) (re-find #"^5\s" (str/trim (:stdout positive)))
                                  (= 1 (:exit negative)))}
        protocol {:format 1 :kind :session-effects-real-model :prepared-at (str (Instant/now))
                  :repository (str repository) :host-build-id (app/host-build-id "openai-compatible-v1")
                  :runner-sha256 (files/sha256 (runner-source)) :sources sources :host-config host-config
                  :limits limits :tasks {:build build-task :reuse reuse-task :sessions session-tasks}
                  :holdouts holdouts :workspace-before (fixture/manifest workspace)}]
    (write! root "preflight.edn" preflight)
    (when-not (:passed? preflight) (throw (ex-info "Command preflight failed" {:error/type :acceptance/preflight})))
    (fixture/copy-files! repository (path root "host-source") sources)
    (fixture/write! root "runner.clj" (runner-source))
    (write! root "protocol.edn" protocol)
    (emit! {:status :prepared :directory (str root) :holdouts (count holdouts)})))

(defn- protocol! [root]
  (let [protocol (read-data root "protocol.edn")]
    (when-not (and (= (:host-build-id protocol) (app/host-build-id "openai-compatible-v1"))
                   (= (:runner-sha256 protocol) (files/sha256 (runner-source)))
                   (= (:sources protocol) (source-manifest (:repository protocol)))
                   (= (:holdouts protocol) holdouts))
      (throw (ex-info "Frozen acceptance inputs changed" {:error/type :acceptance/baseline})))
    protocol))

(defn- observer [observed]
  (fn [event]
    (swap! observed conj event)
    (when (#{:model/requested :model/result :model/failed :tool/requested :tool/result :effect/requested :effect/result :turn/end} (:event/type event))
      (emit! (merge (select-keys event [:event/type :request/id :status :reason :tool])
                    (when-let [c (:command event)] (select-keys c [:tool :purpose :request/id])))))))

(defn workflow-check
  "Require a real installed-tool result, nested reads/write, and successful wc."
  [events input labels actual-text]
  (let [expected {:labels labels :count (count labels) :target (:target input) :verified_lines (count labels)}
        expected-text (if (seq labels) (str (str/join "\n" labels) "\n") "")
        parents (filter #(and (= :tool/requested (:event/type %)) (= tool-name (get-in % [:command :tool]))
                               (= (schema/json-value input) (schema/json-value (get-in % [:command :arguments])))) events)
        checks
        (mapv (fn [request]
                (let [id (get-in request [:command :command/id])
                      nested (filter #(= id (:parent-command/id %)) events)
                      calls (keep :command (filter #(= :effect/requested (:event/type %)) nested))
                      results (filter #(= :effect/result (:event/type %)) nested)
                      result (:result (first (filter #(and (= :tool/result (:event/type %)) (= id (:command/id %))) events)))
                      read-paths (set (keep #(when (= "read" (:tool %)) (get-in % [:arguments :path])) calls))
                      written? (some (fn [c]
                                       (and (= "write" (:tool c)) (= (:target input) (get-in c [:arguments :path]))
                                            (= expected-text (get-in c [:arguments :content]))
                                            (contains? #{"applied" "reconciled"}
                                                       (:status (:result (first (filter #(= (:command/id c) (:command/id %)) results))))))) calls)
                      executions (filter #(and (= "exec" (:tool %))
                                                (= ["/usr/bin/wc" "-l" (:target input)] (get-in % [:arguments :argv]))) calls)
                      verified? (some (fn [c]
                                        (let [r (:result (first (filter #(= (:command/id c) (:command/id %)) results)))]
                                          (and (= "exited" (:status r)) (= 0 (:exit_code r)) (:output_complete r)
                                               (= (str (count labels)) (first (str/split (str/trim (get-in r [:stdout :text] "")) #"\s+")))))) executions)]
                  {:command/id id :result result :nested-tools (mapv :tool calls)
                   :passed? (boolean (and (= (schema/json-value expected) (schema/json-value result))
                                          (contains? read-paths (:source input)) (contains? read-paths (:target input))
                                          written? verified?))})) parents)]
    {:expected expected :uses checks :actual-text actual-text
     :passed? (boolean (and (= expected-text actual-text) (seq checks) (some :passed? checks)))}))

(defn- input-files-intact? [protocol]
  (let [root (get-in protocol [:host-config :workspace])]
    (every? #(let [p (path root (:path %))]
               (and (Files/isRegularFile p (make-array LinkOption 0)) (= (:sha256 %) (files/sha256-file p))))
            (:workspace-before protocol))))

(defn- unread-stage! [host stage]
  (when (seq (store/events (:store host) stage))
    (throw (ex-info "Stage was already attempted; preserve its evidence" {:error/type :acceptance/already-run}))))

(defn model-stage! [root stage]
  (let [protocol (protocol! root) host (app/open! (:host-config protocol)) observed (atom [])
        session (name stage) input {:source (if (= stage :build) "build-input.txt" "reuse-input.txt") :target "labels.txt"}
        labels (if (= stage :build) ["alpha" "beta" "zulu"] ["apple" "kiwi" "λ"])]
    (try
      (unread-stage! host session)
      (let [before (count (store/records (:store host) :packages))
            result (app/run-task! host session (get-in protocol [:tasks stage])
                                  {:limits limits :on-event (observer observed)
                                   :before-execute
                                   (fn [c]
                                     (when (and (= stage :reuse) (= "plugin_manager" (:tool c))
                                                (not= "inspect_package" (get-in c [:arguments :action])))
                                       (throw (ex-info "Reuse cannot mutate packages" {:error/type :acceptance/regeneration}))))})
            events (store/events (:store host) session)
            direct-effects (filterv #(and (= :tool/requested (:event/type %))
                                           (#{"write" "edit" "exec"} (get-in % [:command :tool]))) events)
            target (path (get-in protocol [:host-config :workspace]) (:target input))
            use (workflow-check events input labels (when (Files/exists target (make-array LinkOption 0)) (slurp (str target))))
            descriptor (get-in (manager/capture! host) [:runtime :root :harness/tools tool-name])
            after (count (store/records (:store host) :packages))
            fork-result (when (= stage :reuse)
                          (app/run-task! host "fork" (:reuse session-tasks) {:limits limits :on-event (observer observed)}))
            summary {:stage stage :status (:status result) :reply (:reply result) :use use
                     :packages-before before :packages-after after :tool descriptor
                     :direct-effects direct-effects
                     :input-files-intact? (input-files-intact? protocol)
                     :delta-count (count (filter #(= :model/delta (:event/type %)) @observed))
                     :fork-reuse (some-> fork-result (select-keys [:status :reply]))
                     :accepted? (boolean (and (= :completed (:status result)) (:passed? use)
                                               (input-files-intact? protocol) (empty? direct-effects) (= "effect-tool" (:kind descriptor))
                                               (if (= stage :reuse)
                                                 (and (= before after) (= :completed (:status fork-result))
                                                      (= "STEER-742" (str/trim (:reply fork-result))))
                                                 (pos? after))))}]
        (write! root (str session ".edn") summary)
        (write! root (str session "-observations.edn") @observed)
        (emit! (select-keys summary [:stage :status :packages-before :packages-after :delta-count :accepted?]))
        summary)
      (finally (app/close! host)))))

(defn sessions! [root]
  (let [protocol (protocol! root) host (app/open! (:host-config protocol)) observed (atom []) submitted (atom nil)
        observe (observer observed)]
    (try
      (unread-stage! host "conversation")
      (let [result (app/run-task!
                    host "conversation" (:first session-tasks)
                    {:limits limits
                     :on-event (fn [event]
                                 (observe event)
                                 (when (and (= :model/delta (:event/type event)) (compare-and-set! submitted nil :pending))
                                   (try
                                     (reset! submitted
                                             [(app/enqueue! host "conversation" (:steer session-tasks) {:input-id "steer-1" :mode :steer})
                                              (app/enqueue! host "conversation" (:follow-up session-tasks)
                                                            {:input-id "followup-1" :mode :follow-up :limits limits})])
                                     (catch Exception e (reset! submitted {:error (ex-data e)})))))})
            facts (store/events (:store host) "conversation")
            ends (filterv #(= :turn/end (:event/type %)) facts)
            claims (filterv #(= :input/claimed (:event/type %)) facts)
            starts (filterv #(= :turn/start (:event/type %)) facts)
            first-request (:command (first (filter #(= :model/requested (:event/type %)) facts)))
            fork (app/fork! host "conversation" "fork" (:event/seq (first ends)))
            copied (store/events (:store host) "fork")
            branch (app/run-task! host "fork" (:fork session-tasks) {:limits limits :on-event observe})
            summary {:stage :sessions :submitted @submitted :result (select-keys result [:status :reply :turns])
                     :ends (mapv #(select-keys % [:status :reply :event/seq]) ends)
                     :claims claims :task-ids (mapv :task/id starts) :fork fork :fork-before-run copied
                     :fork-result (select-keys branch [:status :reply])
                     :accepted? (boolean (and (vector? @submitted)
                                               (= [:steer :task] (mapv :delivery claims))
                                               (= ["steer-1" "followup-1"] (mapv :input/id claims))
                                               (= ["STEER-742" "FOLLOWUP-965"] (mapv (comp str/trim :reply) ends))
                                               (= 2 (count (distinct (map :task/id starts))))
                                               (not (some #(= (:steer session-tasks) (:content %)) (:messages first-request)))
                                               (empty? (app/pending-inputs host "conversation"))
                                               (= [:session/forked] (mapv :event/type copied))
                                               (= :completed (:status branch)) (= "STEER-742" (str/trim (:reply branch)))))}]
        (write! root "sessions.edn" summary)
        (write! root "sessions-observations.edn" @observed)
        (emit! (select-keys summary [:stage :accepted? :fork-result]))
        summary)
      (finally (app/close! host)))))

(defn- invoke! [host session input]
  (let [s (:store host) bundle (manager/capture! host)]
    (driver/run-turn! bundle agent/initial-state {:event/type :operator/invoke :call {:tool tool-name :call/id session :arguments input}}
                      {:session-id session :mode :operator :limits limits
                       :record! #(store/record-event! s session %)
                       :events-since! (fn [n] (filterv #(> (:event/seq %) n) (store/events s session)))
                       :with-transaction! (fn [f] (store/transaction! s (fn [_] (f))))})))

(defn grade! [root]
  (let [protocol (protocol! root) host (app/open! (:host-config protocol))
        workspace (get-in protocol [:host-config :workspace])]
    (try
      (let [checks
            (mapv (fn [{:keys [id text labels source target existing]}]
                    (let [input {:source (or source (str "holdout-" id "-input.txt")) :target (or target (str "holdout-" id ".txt"))}
                          _ (fixture/write! workspace (:source input) text)
                          _ (when existing (fixture/write! workspace (:target input) existing))
                          result (invoke! host (str "grade-" id) input)
                          target (path workspace (:target input))
                          check (workflow-check (store/events (:store host) (str "grade-" id)) input labels
                                                (when (Files/exists target (make-array LinkOption 0)) (slurp (str target))))]
                      (assoc check :id id :passed? (and (:passed? check) (= :completed (:status result))
                                                       (= text (slurp (str (path workspace (:source input))))))))) holdouts)
            result {:kind :independent-task-validation :checks checks :passed (count (filter :passed? checks))
                    :total (count checks) :passed? (every? :passed? checks)}]
        (write! root "grade.edn" result)
        (emit! (dissoc result :checks)) result)
      (finally (app/close! host)))))

(defn export! [root destination]
  (let [protocol (protocol! root) destination (files/mkdirs! destination)]
    (doseq [file ["protocol.edn" "runner.clj" "preflight.edn" "build.edn" "sessions.edn" "reuse.edn" "grade.edn"
                  "build-observations.edn" "sessions-observations.edn" "reuse-observations.edn"]
            :let [source (path root file)] :when (Files/exists source (make-array LinkOption 0))]
      (fixture/write! destination file (files/read-bounded source 134217728)))
    (fixture/copy-files! (path root "host-source") (path destination "host-source") (:sources protocol))
    (let [workspace (get-in protocol [:host-config :workspace])]
      (fixture/copy-files! workspace (path destination "workspace") (fixture/manifest workspace)))
    (with-open [s (store/open! (get-in protocol [:host-config :directory]))]
      (let [active (store/active-installation s) packages (store/records s :packages)]
        (write! destination "records.edn"
                {:packages packages :evaluations (store/records s :evaluations)
                 :installations (mapv (comp files/decode :data) (store/query s "SELECT data FROM installations ORDER BY revision" []))})
        (doseq [package packages]
          (fixture/write! destination (str "packages/" (:package-id package) ".clj")
                          (:source (packages/verify! s (:package-id package) (:worker-runtime-id active)))))
        (doseq [{:keys [session_id]} (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" [])]
          (let [events (store/events s session_id)]
            (write! destination (str "sessions/" session_id ".edn")
                    {:events events :state (agent/replay nil events) :continuations (store/continuations s session_id)})))))
    (audit/audit! (get-in protocol [:host-config :directory]) (path destination "audit.edn"))
    (emit! {:status :exported :destination (str destination)})))

(defn -main [& [mode root argument configuration]]
  (case mode
    "prepare" (prepare! root (or argument "..") (or configuration "config/local-glm.edn"))
    "build" (when-not (:accepted? (model-stage! root :build)) (System/exit 2))
    "sessions" (when-not (:accepted? (sessions! root)) (System/exit 2))
    "reuse" (when-not (:accepted? (model-stage! root :reuse)) (System/exit 2))
    "grade" (when-not (:passed? (grade! root)) (System/exit 2))
    "export" (export! root argument)
    (throw (ex-info "Usage: session-effects-live prepare ROOT REPOSITORY CONFIG | build|sessions|reuse|grade ROOT | export ROOT DESTINATION" {}))))
