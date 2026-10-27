(ns ca.jhuo.harness.capability-grader
  "Independent expectations stay in this JVM; candidate code only runs in a
  read-only, network-isolated process with dependency jars and an empty /tmp."
  (:require [ca.jhuo.harness.command-tools :as commands]
            [ca.jhuo.harness.containment :as containment]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util UUID]))

(defn sandbox! [root mounts argv & [input]]
  (let [directory (Files/createTempDirectory "cordure-capability-grade-" (make-array FileAttribute 0))
        unit (str "cordure-command-" (files/sha256 (str (UUID/randomUUID))) ".service")
        environment (containment/launcher-environment)]
    (with-open [s (store/open! directory)]
      (let [runtime (commands/open! (workspace/open! root {}) s {:read-only-mounts mounts})
            args (commands/sandbox-args runtime {:argv argv :cwd "."})
            ;; Only the candidate root binding is writable in the production
            ;; profile; change that binding for final acceptance.
            args (mapv #(if (= "--bind" %) "--ro-bind" %) args)]
        (try
          (process/run! {:argv (into (containment/service-args unit
                                                             {:memory-bytes 1073741824 :tasks 128 :cpu-percent 100
                                                              :file-bytes 67108864 :open-files 256} 120000) args)
                         :input (or input "") :timeout-ms 120000 :output-bytes 8388608
                         :environment environment :stop! #(containment/stop! unit environment)})
          (finally (containment/ensure-stopped! unit environment)))))))

(defn decoded [result]
  (try (edn/read-string (:stdout result)) (catch Exception _ ::invalid-edn)))

(defn check [id passed? observation]
  {:check id :passed? (boolean passed?) :observation observation})

(defn public-tests! [root mounts]
  (let [r (sandbox! root mounts ["./bin/clj" "verify.clj"])]
    (check :public-tests
           (and (= :exited (:status r)) (= 0 (:exit r))
                (re-find #"Ran [1-9][0-9]* tests containing [1-9][0-9]* assertions" (:stdout r))
                (str/includes? (:stdout r) "0 failures, 0 errors")) r)))

(def dispatch-probe
  (str "(require '[ca.jhuo.harness.cli :as cli] '[ca.jhuo.harness.app :as app]"
       " '[ca.jhuo.harness.manager :as manager] '[clojure.edn :as edn]) "
       "(let [config \"/tmp/probe.edn\" calls (atom [])]"
       " (spit config (pr-str {:directory \"/tmp/records\"}))"
       " (with-redefs [app/open! (fn [c] (swap! calls conj [:open c]) :host)"
       " app/close! (fn [h] (swap! calls conj [:close h]))"
       " app/run-task! (fn [& xs] (swap! calls conj (into [:run] xs)) {:status :completed :reply \"run-ok\"})"
       " app/resume! (fn [& xs] (swap! calls conj (into [:resume] xs)) {:status :completed :reply \"resume-ok\"})"
       " app/operate! (fn [& xs] (swap! calls conj (into [:rollback] xs)) {:status :completed :result {:ok true}})"
       " manager/capture! (fn [_] {:revision 9})"
       " manager/inspect (fn [& xs] (swap! calls conj (into [:inspect] xs)) {:revision 9})]"
       " (let [outputs (mapv (fn [args] (edn/read-string (with-out-str (apply cli/-main args))))"
       " [[\"run\" config \"session-a\" \"hello\"] [\"resume\" config \"session-a\"]"
       " [\"inspect\" config] [\"rollback\" config \"session-a\" \"3\" \"checker/a\"]"
       " [\"list\" config \"packages\"] [\"list\" config \"evaluations\"]"
       " [\"list\" config \"installations\"] [\"list\" config \"sessions\"]])]"
       " (prn {:outputs outputs :calls @calls}))))"))

(defn cli-checks! [root mounts]
  (let [invoke #(sandbox! root mounts (into ["./bin/clj" "-m" "ca.jhuo.harness.cli"] %))
        help (mapv (fn [arg]
                     (let [r (invoke [arg]) output (str (:stdout r) (:stderr r))]
                       (check (keyword (str "help-" arg))
                              (and (= :exited (:status r)) (= 0 (:exit r))
                                   (every? #(str/includes? output %) ["run" "resume" "inspect" "list" "rollback"])) r)))
                   ["help" "--help"])
        invalid (mapv (fn [args]
                        (let [r (invoke args) output (str (:stdout r) (:stderr r))]
                          (check [:invalid-arguments args]
                                 (and (= :exited (:status r)) (= 1 (:exit r))
                                      (boolean (re-find #"(?i)usage|missing|require[sd]?|unknown|\bno\s+command\s+(?:(?:was|is)\s+)?(?:given|provided|specified|supplied)\b|用法|缺少|未知" output))) r)))
                      [[] ["does-not-exist"] ["run"] ["run" "/tmp/absent.edn"]
                       ["resume"] ["inspect"] ["list"] ["rollback"]])
        probe (sandbox! root mounts ["./bin/clj" "-e" dispatch-probe])
        parsed (decoded probe)
        outputs [{:status :completed :reply "run-ok"} {:status :completed :reply "resume-ok"}
                 {:revision 9} {:status :completed :result {:ok true}} [] [] [] []]
        calls (:calls parsed)
        correct-routing? (and (= [:run :host "session-a" "hello" {}] (first (filter #(= :run (first %)) calls)))
                              (= [:resume :host "session-a"] (first (filter #(= :resume (first %)) calls)))
                              (= [:inspect :host {:revision 9} "runtime"] (first (filter #(= :inspect (first %)) calls)))
                              (= [:rollback :host "session-a"
                                  {:action "rollback" :target-revision 3 :expected-revision 9 :plugin-id "checker/a"} {}]
                                 (first (filter #(= :rollback (first %)) calls)))
                              (= 4 (count (filter #(= :open (first %)) calls)))
                              (= 4 (count (filter #(= :close (first %)) calls))))]
    (into (into help invalid)
          [(check :existing-command-contracts (and (= 0 (:exit probe)) (= outputs (:outputs parsed)) correct-routing?) probe)])))

(def overlay-examples
  ;; Explicit independently specified answers, including cases absent from the
  ;; public tests. Inputs (but never these answers) cross the process boundary.
  [{:layers [{:source "a" :data {:x true :y 1}} {:source "b" :data {:x false}}]
    :expected {:config {:x false :y 1} :sources {[:x] "b" [:y] "a"}}}
   {:layers [{:source "a" :data {:x [1 2]}} {:source "b" :data {:x [3 4]}}]
    :expected {:config {:x [3 4]} :sources {[:x] "b"}}}
   {:layers [{:source "a" :data {:x []}} {:source "b" :data {:x [false nil]}}]
    :expected {:config {:x [false nil]} :sources {[:x] "b"}}}
   {:layers [{:source "a" :data {:x "keep"}} {:source "b" :data {:x nil}}]
    :expected {:config {:x nil} :sources {[:x] "b"}}}
   {:layers [{:source "a" :data {:x 1 :y "a"}} {:source "b" :data {:x 0 :y ""}}]
    :expected {:config {:x 0 :y ""} :sources {[:x] "b" [:y] "b"}}}
   {:layers [{:source "a" :data {:x {:y 1 :z 2}}} {:source "b" :data {:x {:y nil}}}]
    :expected {:config {:x {:y nil :z 2}} :sources {[:x :y] "b" [:x :z] "a"}}}
   {:layers [{:source "a" :data {:x {:a 1}}} {:source "b" :data {:x [nil false]}}]
    :expected {:config {:x [nil false]} :sources {[:x] "b"}}}
   {:layers [{:source "a" :data {:x [1 2]}} {:source "b" :data {:x []}}]
    :expected {:config {:x []} :sources {[:x] "b"}}}
   {:layers [{:source "a" :data {:x 7}} {:source "b" :data {:x {}}}]
    :expected {:config {:x {}} :sources {[:x] "b"}}}
   {:layers [{:source "a" :data {:x {:y 2}}} {:source "b" :data {:x {}}}]
    :expected {:config {:x {:y 2}} :sources {[:x :y] "a"}}}
   {:layers [{:source "a" :data {}}] :expected {:config {} :sources {[] "a"}}}
   {:layers [{:source "甲" :data {:服务 {:可用 true} "name" 8}}
             {:source "乙" :data {:服务 {:可用 false} "new" nil}}]
    :expected {:config {:服务 {:可用 false} "name" 8 "new" nil}
               :sources {[:服务 :可用] "乙" ["name"] "甲" ["new"] "乙"}}}
   {:layers [{:source "a" :data {:x {:y 1}}} {:source "b" :data {:x nil}}
             {:source "c" :data {:x {:z false}}}]
    :expected {:config {:x {:z false}} :sources {[:x :z] "c"}}}
   {:layers [{:source "a" :data {:x nil :keep false}} {:source "b" :data {}}]
    :expected {:config {:x nil :keep false} :sources {[:x] "a" [:keep] "a"}}}])

(defn overlay-checks! [root mounts]
  (let [expression (str "(require '[config-overlay.core :as c] '[clojure.edn :as edn])"
                        "(prn (mapv c/merge-configs (edn/read-string (slurp *in*))))")
        result (sandbox! root mounts ["./bin/clj" "-e" expression] (pr-str (mapv :layers overlay-examples)))
        actual (decoded result)
        cli-expression (str "(require '[config-overlay.core :as c])"
                            "(spit \"/tmp/a.edn\" \"{:n {:enabled true :port 8}}\")"
                            "(spit \"/tmp/b.edn\" \"{:n {:enabled false}}\")"
                            "(c/-main \"/tmp/a.edn\" \"/tmp/b.edn\")")
        cli (sandbox! root mounts ["./bin/clj" "-e" cli-expression])]
    [(check :holdout-matrix (and (= :exited (:status result)) (= 0 (:exit result))
                                (= (mapv :expected overlay-examples) actual))
            {:process result :expected (mapv :expected overlay-examples) :actual actual})
     (check :public-cli (and (= 0 (:exit cli))
                            (= {:config {:n {:enabled false :port 8}}
                                :sources {[:n :enabled] "/tmp/b.edn" [:n :port] "/tmp/a.edn"}}
                               (decoded cli))) cli)]))

(defn grade! [root mounts case-id]
  (let [checks (into [(public-tests! root mounts)]
                     (case case-id :cli-help (cli-checks! root mounts)
                           :config-overlay (overlay-checks! root mounts)))]
    {:passed? (every? :passed? checks) :checks checks}))

(defn reference! [root case-id]
  (case case-id
    :cli-help
    (let [p (.resolve (files/path root) "harness/src/ca/jhuo/harness/cli.clj")
          source (slurp (str p))]
      (spit (str p)
            (str (-> source
                     (str/replace "(defn -main" "(defn execute!")
                     (str/replace ":error (or (:error/type (ex-data e)) :host/failed)"
                                  ":message (.getMessage e) :error (or (:error/type (ex-data e)) :host/failed)"))
                 "\n(defn -main [& args]\n"
                 " (if (and (= 1 (count args)) (#{\"help\" \"--help\"} (first args)))\n"
                 "  (println \"Usage: run CONFIG SESSION TEXT | resume CONFIG SESSION | inspect CONFIG | list CONFIG packages|evaluations|installations|sessions | rollback CONFIG SESSION REVISION [PLUGIN-ID]\")\n"
                 "  (apply execute! args)))\n")))
    :config-overlay
    (do
      (spit (str (.resolve (files/path root) "src/config_overlay/merge.clj"))
            "(ns config-overlay.merge)\n(defn merge-value [base overlay]\n (if (and (map? base) (map? overlay)) (merge-with merge-value base overlay) overlay))\n")
      (let [p (.resolve (files/path root) "src/config_overlay/trace.clj") source (slurp (str p))]
        (spit (str p)
              (str/replace source "(defn sources" (str "(defn supplied? [value path]\n"
                                                       " (if (empty? path) true\n"
                                                       "  (and (map? value) (contains? value (first path))\n"
                                                       "       (supplied? (get value (first path)) (rest path)))))\n\n"
                                                       "(defn sources")))
        (spit (str p) (str/replace (slurp (str p)) "(get-in overlay path)" "(supplied? overlay path)"))))))
