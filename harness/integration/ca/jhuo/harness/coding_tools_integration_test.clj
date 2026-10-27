(ns ca.jhuo.harness.coding-tools-integration-test
  (:require [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.command-tools :as commands]
            [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files LinkOption]))

(declare bundle invoke!)

(deftest cancellation-does-not-release-workspace-while-publication-is-in-flight
  (let [root (temp-dir) entered (promise) release (promise) started (promise)
        cancelled (atom false)]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {})})
            ws (:workspace c) b (bundle c)
            _ (files/write-new! (.resolve root "shared") "before")
            prepared (workspace/prepare-mutation! ws :write
                                                  {:path "shared" :expected_version (files/sha256 "before") :content "after"} {})
            blocked (assoc ws :fault (fn [stage _]
                                      (when (= stage :workspace-before-publish)
                                        (deliver entered true)
                                        (when (= ::timeout (deref release 10000 ::timeout))
                                          (throw (ex-info "Publication latch timed out" {}))))))
            first-write (future (workspace/mutate! blocked prepared {:cancelled? #(deref cancelled)} false))]
        (try
          (is (= true (deref entered 10000 ::timeout)))
          (reset! cancelled true)
          (let [command (future (deliver started true)
                                (invoke! b s "exec" {:argv ["/bin/cat" "shared"]} "serialized"))]
            (is (= true (deref started 1000 ::timeout)))
            ;; Bounded observation while a deterministic latch holds the mutex.
            (is (= ::blocked (deref command 100 ::blocked)))
            (deliver release true)
            (is (= "applied" (:status (deref first-write 10000 {}))))
            (is (= "after" (get-in (deref command 15000 {}) [:value :stdout :text])))
            (is (= :workspace/stale (:error/type (error-data #(workspace/mutate! ws prepared {} false)))))
            (is (= "after" (slurp (str (.resolve root "shared"))))))
          (finally (deliver release true)))))))

(defn bundle [coding-runtime]
  (runtime/prepare-harness seed/host (seed/catalog (coding/plugins coding-runtime))))

(defn invoke! [b s tool arguments id & [options]]
  (let [context (merge {:state {:session/id "tools"}} options)
        command (driver/prepare-command b {:command/id id :request/id (str id "/1") :attempt 1
                                          :command/type :tool/invoke :call/id id :tool tool :arguments arguments} context)]
    (store/record-event! s "tools" (protocol/requested-event command))
    (let [event (driver/execute-command! b command context)]
      (store/record-event! s "tools" event)
      {:command command :value (:result event)})))

(deftest exec-preserves-literal-arguments-before-the-isolated-process-starts
  (let [root (temp-dir)
        service-args containment/service-args
        arguments ["${CORDURE_ARGV_PROBE}" "prefix-${CORDURE_ARGV_PROBE}-suffix"
                   "$$" "awk {print $0}" "" "literal%specifier"]
        script (str "CORDURE_ARGV_PROBE=child-value\n"
                    "printf '%s\\n' \"${CORDURE_ARGV_PROBE}\" \"${#CORDURE_ARGV_PROBE}\"\n"
                    "cat <<'LITERAL'\n${CORDURE_ARGV_PROBE}\n$$\nLITERAL\n")]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {})})
            b (bundle c)]
        ;; A synthetic value belongs only to the transient service environment.
        ;; bubblewrap must clear it, and the service manager must not splice it
        ;; into command arguments before the isolated process is even started.
        (with-redefs [containment/service-args
                      (fn [unit limits timeout]
                        (into (pop (service-args unit limits timeout))
                              ["--setenv=CORDURE_ARGV_PROBE=host-sentinel" "--"]))]
          (let [literal (invoke! b s "exec" {:argv (into ["/usr/bin/printf" "%s\n"] arguments)} "literal-argv")
                shell (invoke! b s "exec" {:argv ["/bin/sh" "-c" script]} "shell-argv")
                environment (invoke! b s "exec"
                                     {:argv ["/usr/bin/python3" "-c"
                                             "import os; print(os.environ.get('CORDURE_ARGV_PROBE', 'absent'))"]}
                                     "environment-argv")]
            (doseq [result [literal shell environment]]
              (is (= "exited" (get-in result [:value :status])))
              (is (= 0 (get-in result [:value :exit_code]))))
            (is (= (str (str/join "\n" arguments) "\n") (get-in literal [:value :stdout :text])))
            (is (= "child-value\n11\n${CORDURE_ARGV_PROBE}\n$$\n" (get-in shell [:value :stdout :text])))
            (is (= "absent\n" (get-in environment [:value :stdout :text])))))))))

(deftest command-timeout-constraints-are-visible-and-invalid-input-can-be-corrected
  (let [root (temp-dir)]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root
                              :coding (coding/configure! root {:limits {:command-timeout-ms 5000
                                                                       :max-command-timeout-ms 10000}})})
            b (bundle c)
            descriptor (get-in b [:runtime :root :harness/tools "exec"])
            args {:argv ["/bin/sh" "-c" "printf done > marker"] :timeout_ms 10001}
            direct-error (error-data #(commands/prepare! (:commands c) {:command/id "direct" :arguments args} {}))
            rejected (invoke! b s "exec" args "invalid-timeout")]
        (is (= 10000 (get-in descriptor [:input-schema :properties :timeout_ms :maximum])))
        (is (str/includes? (:description descriptor) "between 1 and 10000"))
        (is (str/includes? (:description descriptor) "omitting it uses 5000"))
        (is (= {:error/type :command/arguments :field "timeout_ms" :minimum 1 :maximum 10000 :provided 10001}
               direct-error))
        (is (= :schema/invalid (get-in rejected [:value :error :code])))
        (is (= [{:code :maximum :path ["timeout_ms"]}]
               (get-in rejected [:value :error :details :problems])))
        (is (Files/notExists (.resolve root "marker") (make-array LinkOption 0)))
        (is (= 0 (get-in (invoke! b s "exec" (assoc args :timeout_ms 10000) "valid-timeout") [:value :exit_code])))
        (is (= "done" (slurp (str (.resolve root "marker")))))))))

(deftest workspace-window-constraints-follow-the-active-configuration
  (doseq [limits [{} {:read-lines 1 :max-read-lines 2 :search-results 1 :max-search-results 2}]]
    (let [root (temp-dir)]
      (doseq [name ["a.txt" "b.txt" "c.txt"]]
        (files/write-new! (.resolve root name) "match\nsecond\nthird\n"))
      (with-open [s (store/open! (temp-dir))]
        (let [c (coding/open! s {:workspace root :coding (coding/configure! root {:limits limits})})
              b (bundle c) ws (:workspace c)]
          (doseq [[tool arguments maximum default result-key direct code]
                  [["read" {:path "a.txt"} :max-read-lines :read-lines :lines
                    #(workspace/read! ws % {}) :workspace/window]
                   ["glob" {:pattern "*.txt"} :max-search-results :search-results :results
                    #(workspace/search! ws :glob % {}) :workspace/search-limit]
                   ["grep" {:pattern "match"} :max-search-results :search-results :results
                    #(workspace/search! ws :grep % {}) :workspace/search-limit]]]
            (let [maximum (get-in ws [:limits maximum]) default (get-in ws [:limits default])
                  descriptor (get-in b [:runtime :root :harness/tools tool])
                  invalid (assoc arguments :limit (inc maximum))
                  rejected (invoke! b s tool invalid (str tool "-over-limit"))]
              (is (= maximum (get-in descriptor [:input-schema :properties :limit :maximum])))
              (is (str/includes? (:description descriptor) (str "between 1 and " maximum)))
              (is (str/includes? (:description descriptor) (str "omitting it uses " default)))
              (is (= code (:error/type (error-data #(direct invalid)))))
              (is (= :schema/invalid (get-in rejected [:value :error :code])))
              (is (= [{:code :maximum :path ["limit"]}]
                     (get-in rejected [:value :error :details :problems])))
              (is (= (min 3 maximum)
                     (count (get-in (invoke! b s tool (assoc arguments :limit maximum) (str tool "-at-limit"))
                                    [:value result-key]))))
              (is (= (min 3 default)
                     (count (get-in (invoke! b s tool arguments (str tool "-default")) [:value result-key])))))))))))

(deftest retained-output-publishes-and-enforces-its-window-bound
  (let [root (temp-dir)]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {})}) b (bundle c)
            descriptor (get-in b [:runtime :root :harness/tools "exec_output"])
            result (invoke! b s "exec" {:argv ["/usr/bin/printf" "one\ntwo\nthree\n"]} "window-command")
            invalid {:execution_id "window-command" :limit 2001}
            rejected (invoke! b s "exec_output" invalid "output-over-limit")]
        (is (= 0 (get-in result [:value :exit_code])))
        (is (= 2000 (get-in descriptor [:input-schema :properties :limit :maximum])))
        (is (str/includes? (:description descriptor) "omitting it uses 200"))
        (is (= :command/output-access
               (:error/type (error-data #(commands/output! (:commands c) invalid {:state {:session/id "tools"}})))))
        (is (= :schema/invalid (get-in rejected [:value :error :code])))
        (is (= [{:code :maximum :path ["limit"]}]
               (get-in rejected [:value :error :details :problems])))
        (is (= ["one" "two" "three"]
               (mapv :text (get-in (invoke! b s "exec_output" (assoc invalid :limit 2000) "output-at-limit")
                                  [:value :lines]))))))))

(deftest split-utf8-streams-and-cancellation-retain-honest-output
  (let [root (temp-dir)]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {:limits {:command-inline-bytes 16}})})
            b (bundle c)
            text "中文\n没有尾部换行"
            result (invoke! b s "exec"
                            {:argv ["/usr/bin/python3" "-c"
                                    "import os\nfor b in '中文\\n没有尾部换行'.encode(): os.write(1,bytes([b]))\nfor b in '错🙂'.encode(): os.write(2,bytes([b]))"]} "utf8")
            raw (.resolve (:logs (:commands c)) (files/sha256 "utf8"))
            page1 (invoke! b s "exec_output" {:execution_id "utf8" :offset 1 :limit 1} "utf8-page1")
            ;; Increase only the reader budget to retrieve the complete long line.
            reader (assoc-in (:commands c) [:limits :command-inline-bytes] 128)
            page2 (commands/output! reader {:execution_id "utf8" :offset 2 :limit 1} {:state {:session/id "tools"}})]
        (is (= 0 (get-in result [:value :exit_code])))
        (is (true? (get-in result [:value :stdout :truncated])))
        (is (true? (get-in result [:value :output_complete])))
        (is (= text (slurp (str (.resolve raw "stdout")))))
        (is (= "错🙂" (slurp (str (.resolve raw "stderr")))))
        (is (= ["中文"] (mapv :text (get-in page1 [:value :lines]))))
        (is (= ["没有尾部换行"] (mapv :text (:lines page2))))
        (is (zero? (:next-offset page2)))
        (let [marker (.resolve root "cancel-ready")
              stopped (invoke! b s "exec" {:argv ["/bin/sh" "-c" "sleep 60 & touch cancel-ready; wait"]}
                               "cancel-child" {:cancelled? #(Files/exists marker (make-array LinkOption 0))})
              state (process/run! {:argv ["/usr/bin/systemctl" "--user" "show"
                                          (get-in stopped [:command :tool/input :unit]) "--property=ActiveState" "--value"]
                                   :timeout-ms 2000 :output-bytes 4096})]
          (is (= "cancelled" (get-in stopped [:value :status])))
          (is (false? (get-in stopped [:value :output_complete])))
          (is (not (#{"active\n" "activating\n" "deactivating\n"} (:stdout state)))))))))

(deftest commands-have-a-real-isolated-workspace-and-readable-retained-output
  (let [root (temp-dir) outside (temp-dir)
        _ (files/write-new! (.resolve outside "not-mounted") "private")]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {:limits {:command-inline-bytes 64}})})
            b (bundle c)
            r (invoke! b s "exec"
                       {:argv ["/bin/sh" "-c" "printf 'hello\n'; printf 'diagnostic\n' >&2; printf done > marker; test ! -e \"$1\"; test -z \"${DEEPSEEK_API_KEY+x}\""
                               "probe" (str (.resolve outside "not-mounted"))]} "normal")]
        (is (= "exited" (get-in r [:value :status])) (pr-str (:value r)))
        (is (= 0 (get-in r [:value :exit_code])))
        (is (= "done" (slurp (str (.resolve root "marker")))))
        (is (= "hello\n" (get-in r [:value :stdout :text])))
        (let [more (invoke! b s "exec" {:argv ["/bin/sh" "-c" "i=0; while [ \"$i\" -lt 40 ]; do printf 'line-%s\n' \"$i\"; i=$((i+1)); done"]} "large")
              output (invoke! b s "exec_output" {:execution_id "large" :offset 1 :limit 3} "output")]
          (is (true? (get-in more [:value :stdout :truncated])))
          (is (true? (get-in more [:value :output_complete])))
          (is (true? (get-in output [:value :output_complete])))
          (is (= ["line-0" "line-1" "line-2"] (mapv :text (get-in output [:value :lines]))))
          (is (= 4 (get-in output [:value :next-offset])))
          (is (= :command/output-access
                 (:error/type (error-data #(commands/output! (:commands c) {:execution_id "large"}
                                                             {:state {:session/id "another"}}))))))
        (is (= 7 (get-in (invoke! b s "exec" {:argv ["/bin/sh" "-c" "exit 7"]} "nonzero") [:value :exit_code])))
        (let [recovered (commands/recover! (:commands c) (assoc (:command r) :attempt 2) {})]
          (is (= 0 (:exit_code recovered)))
          (is (true? (:recovered recovered))))))))

(deftest interrupted-execution-is-unknown-and-is-never-respawned
  (let [root (temp-dir)]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {})}) b (bundle c)
            context {:state {:session/id "tools"}}
            command (driver/prepare-command b {:command/id "not-started" :request/id "not-started/1" :attempt 1
                                              :command/type :tool/invoke :call/id "not-started" :tool "exec"
                                              :arguments {:argv ["/bin/sh" "-c" "touch must-not-exist"]}} context)]
        (store/record-event! s "tools" (protocol/requested-event command))
        (store/interrupt-commands! s "tools")
        (let [retry (assoc command :attempt 2 :request/id "not-started/2")
              _ (store/record-event! s "tools" (protocol/requested-event retry))
              event (driver/execute-command! b retry context)]
          (store/record-event! s "tools" event)
          (is (= "unknown" (get-in event [:result :status])))
          (is (false? (get-in event [:result :output_complete])))
          (is (Files/notExists (.resolve root "must-not-exist") (make-array LinkOption 0))))))))

(deftest timeout-and-output-limits-are-failures-with-bounded-logs
  (let [root (temp-dir)]
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {:limits {:command-output-bytes 1024}})})
            b (bundle c)
            timed (invoke! b s "exec" {:argv ["/bin/sh" "-c" "sleep 60 & echo $! > child.pid; wait"] :timeout_ms 250} "timeout")
            flood (invoke! b s "exec" {:argv ["/bin/sh" "-c" "while :; do printf 'abcdefghijklmnopqrstuvwxyz\n'; done"]} "flood")]
        (is (not= 0 (get-in timed [:value :exit_code])) (pr-str (:value timed)))
        (is (= "timeout" (get-in timed [:value :status])) (pr-str (:value timed)))
        ;; PIDs printed inside bubblewrap belong to its PID namespace. Inspect
        ;; the owning service, not an unrelated host process with that number.
        (let [state (process/run! {:argv ["/usr/bin/systemctl" "--user" "show"
                                          (get-in timed [:command :tool/input :unit]) "--property=ActiveState" "--value"]
                                   :timeout-ms 2000 :output-bytes 4096})]
          (is (and (= :exited (:status state))
                   (or (#{"inactive\n" "failed\n"} (:stdout state))
                       (and (#{3 4} (:exit state)) (empty? (:stdout state))))) (pr-str state)))
        (is (= "output-limit" (get-in flood [:value :status])) (pr-str (:value flood)))
        (is (false? (get-in flood [:value :output_complete])))
        (let [dir (.resolve (:logs (:commands c)) (files/sha256 "flood"))]
          (is (<= (+ (Files/size (.resolve dir "stdout")) (Files/size (.resolve dir "stderr"))) 1024)))))))

(deftest git-worktree-inspection-resolves-external-read-only-metadata
  (let [repository (temp-dir) root (.resolve (temp-dir) "worktree")
        git! (fn [& arguments]
               (let [r (process/run! {:argv (into ["git" "-C" (str repository)] arguments)})]
                 (when-not (= [:exited 0] ((juxt :status :exit) r))
                   (throw (ex-info "Cannot prepare Git fixture" r)))))]
    (git! "init" "--quiet")
    (files/write-new! (.resolve repository "sample.txt") "original\n")
    (git! "add" "sample.txt")
    (git! "-c" "user.name=Coding Test" "-c" "user.email=coding@example.invalid"
          "-c" "commit.gpgsign=false" "commit" "--quiet" "-m" "fixture")
    (git! "worktree" "add" "--quiet" "--detach" (str root))
    (spit (str (.resolve root "sample.txt")) "changed\n")
    (with-open [s (store/open! (temp-dir))]
      (let [c (coding/open! s {:workspace root :coding (coding/configure! root {})}) b (bundle c)
            diff (invoke! b s "exec" {:argv ["git" "diff" "--no-ext-diff" "--" "sample.txt"]} "git-diff")
            status (invoke! b s "exec" {:argv ["git" "status" "--porcelain"]} "git-status")
            write-index (invoke! b s "exec" {:argv ["git" "add" "sample.txt"]} "git-write")]
        (is (= 0 (get-in diff [:value :exit_code])) (pr-str (:value diff)))
        (is (str/includes? (get-in diff [:value :stdout :text] "") "+changed"))
        (is (= " M sample.txt\n" (get-in status [:value :stdout :text])))
        (is (not= 0 (get-in write-index [:value :exit_code])))
        (is (str/includes? (get-in write-index [:value :stderr :text] "") "Read-only file system"))))))
