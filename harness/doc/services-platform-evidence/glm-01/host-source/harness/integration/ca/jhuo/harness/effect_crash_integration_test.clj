(ns ca.jhuo.harness.effect-crash-integration-test
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.effect-fixture :as fixture]
            [ca.jhuo.harness.effect-tool-test :as data]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files LinkOption]))

(defn- child [directory mode stage interruption]
  (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                        "--enable-native-access=ALL-UNNAMED" "-cp" (System/getProperty "java.class.path")
                        "clojure.main" "-m" "ca.jhuo.harness.effect-fixture"
                        (str directory) mode stage (or interruption "none")]
                 :timeout-ms 90000 :output-bytes 1048576}))

(defn- install! [directory manifest source]
  (let [host (fixture/open! directory)]
    (try
      (let [candidate (fixture/candidate! host "candidate" manifest source)]
        (is (= :accept (get-in candidate [:check :decision])) (pr-str (:check candidate)))
        (is (= :completed (:status (fixture/install! host "install" candidate)))))
      (finally (app/close! host)))))

(defn- facts [directory]
  (with-open [s (store/open! (.resolve directory "store"))] (store/events s "flow")))

(deftest abrupt-jvm-exits-recover-nested-writes-without-repeating-settled-effects
  (doseq [[stage interruption]
          [["decision" nil] ["requested" nil] ["published" nil] ["settled" nil]
           ["published" "cancel"] ["published" "deadline"] ["requested" "cancel"]]]
    (testing (str stage " " interruption)
      (let [directory (temp-dir) root (files/mkdirs! (.resolve directory "workspace"))
            target (.resolve root "target")
            _ (files/write-new! target "before")
            _ (install! directory data/append-manifest data/append-source)
            crashed (child directory "crash" stage nil)
            modified (Files/getLastModifiedTime target (make-array LinkOption 0))]
        (is (= [:exited 67] ((juxt :status :exit) crashed)) (:stderr crashed))
        (is (= stage (:stage (files/decode (slurp (str (.resolve directory "crash.edn")))))))
        (let [resumed (child directory "resume" stage interruption)]
          (is (= [:exited 0] ((juxt :status :exit) resumed)) (:stderr resumed))
          (is (= (if interruption :incomplete :completed) (:status (files/decode (:stdout resumed))))))
        (let [before (facts directory) repeated (child directory "resume" stage nil) after (facts directory)]
          (is (= [:exited 0] ((juxt :status :exit) repeated)) (:stderr repeated))
          ;; Resume may persist unpause, but an already finished turn has no new tool/model facts.
          (is (= before after)))
        (with-open [s (store/open! (.resolve directory "store"))]
          (let [events (store/events s "flow")
                requests (filter #(= :effect/requested (:event/type %)) events)
                results (filter #(= :effect/result (:event/type %)) events)
                write-result (:result (first (filter #(= "write" (:tool %)) results)))]
            (is (= 1 (count (filter #(= "read" (get-in % [:command :tool])) requests))))
            (is (= ["read" "write"] (mapv :tool results)))
            (is (= :idle (:phase (agent/replay nil events))))
            (is (empty? (store/query s "SELECT id FROM commands WHERE status!='settled'" [])))
            (if (and (= stage "requested") interruption)
              (do (is (= "before" (slurp (str target))))
                  (is (= :task/cancelled (get-in write-result [:error :code]))))
              (is (= "before after" (slurp (str target)))))
            (when (#{"published" "settled"} stage)
              (is (= modified (Files/getLastModifiedTime target (make-array LinkOption 0)))))
            (when (= stage "published") (is (= "reconciled" (:status write-result))))))))))

(defn command-package [sleep?]
  (let [argv ["/bin/sh" "-c" (str "printf 'once\\n' >> counter; printf 'retained\\n'; " (if sleep? "sleep 60" "exit 0"))]
        write {:path "second" :content "must not follow an unknown exec" :expected_version "absent"}
        manifest {:format 1 :plugin-id "workflow/exec" :kind "effect-tool" :tool-name "run_effect"
                  :description "Execute a command, then record completion." :entry "plugin/step"
                  :input-schema (contracts/object-schema {} []) :output-schema {:type "object"}
                  :effects ["exec" "write"]
                  :examples [{:input {}
                              :effects [{:tool "exec" :arguments {:argv argv}
                                         :result {:execution_id "mock" :status "exited" :output_complete true :recovered false}}
                                        {:tool "write" :arguments write
                                         :result {:path "second" :status "applied" :before-version "absent" :version "v1" :changes []}}]
                              :output {:status "applied"}}]}
        source (str "(ns plugin) (defn step [{:keys [results]}] (case (count results) "
                    "0 {:type \"call\" :tool \"exec\" :arguments " (pr-str {:argv argv}) "} "
                    "1 {:type \"call\" :tool \"write\" :arguments " (pr-str write) "} "
                    "{:type \"done\" :output {:status (:status (:result (last results)))}}))")]
    {:manifest manifest :source source}))

(deftest real-exec-works-and-interrupted-nested-exec-never-restarts-or-starts-a-following-effect
  (let [directory (temp-dir) {:keys [manifest source]} (command-package false)]
    (install! directory manifest source)
    (is (Files/notExists (.resolve directory "workspace/counter") (make-array LinkOption 0)))
    (let [host (fixture/open! directory)]
      (try
        (let [result (fixture/invoke! host "flow" "run_effect" {})]
          (is (= :completed (:status result)))
          (is (= {:status "applied"} (files/decode (:reply result))))
          (is (= "once\n" (slurp (str (.resolve directory "workspace/counter"))))))
        (finally (app/close! host)))))
  (let [directory (temp-dir) {:keys [manifest source]} (command-package true)]
    (install! directory manifest source)
    (let [crashed (child directory "crash" "exec-running" nil)]
      (is (= [:exited 67] ((juxt :status :exit) crashed)) (:stderr crashed)))
    (let [resumed (child directory "resume" "exec-running" nil)]
      (is (= [:exited 0] ((juxt :status :exit) resumed)) (:stderr resumed))
      (is (= :effect/unknown (get-in (files/decode (:reply (files/decode (:stdout resumed)))) [:error :code]))))
    (is (= "once\n" (slurp (str (.resolve directory "workspace/counter")))))
    (is (Files/notExists (.resolve directory "workspace/second") (make-array LinkOption 0)))
    (let [before (facts directory) again (child directory "resume" "exec-running" nil)]
      (is (= [:exited 0] ((juxt :status :exit) again)) (:stderr again))
      (is (= before (facts directory))))
    (with-open [s (store/open! (.resolve directory "store"))]
      (let [results (filter #(= :effect/result (:event/type %)) (store/events s "flow"))]
        (is (= ["exec"] (mapv :tool results)))
        (is (= "unknown" (get-in (first results) [:result :status])))
        (is (true? (get-in (first results) [:result :recovered]))))
      (is (empty? (store/query s "SELECT id FROM commands WHERE status!='settled'" []))))))
