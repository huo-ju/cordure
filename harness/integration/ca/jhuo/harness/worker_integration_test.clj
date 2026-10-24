(ns ca.jhuo.harness.worker-integration-test
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.worker :as worker]
            [ca.jhuo.harness.support :refer [temp-dir manifest error-data]]
            [clojure.test :refer [deftest is]]))

(def runtime (delay (assoc (worker/probe! (worker/runtime! (temp-dir))) :task-registry (seed/task-registry))))
(def input {:files [] :rule {:from-prefix "demo.domain." :to-prefix "demo.infra." :reachability "direct"}})

(defn run-source
  ([source] (run-source source {} {}))
  ([source limits context]
   (run-source @runtime source limits context))
  ([runtime source limits context]
   (let [r (update runtime :limits merge limits)]
     (with-open [s (store/open! (temp-dir))]
       (let [p (packages/save! s (:id r) "worker-test" manifest source)]
         (worker/invoke! r s (:package-id p) input (merge {:request/id "worker-test/1"} context)))))))

(deftest real-worker-roundtrip-and-cgroup-controls
  (is (= {"memory.max" "536870912" "memory.swap.max" "0" "pids.max" "96" "cpu.max" "100000 100000"}
         (:probe @runtime)))
  (is (= {:violations []}
         (:value (run-source "(ns plugin) (defn check [_] {:violations []})")))))

(deftest load-time-failures-and-protocol-spoofing-remain-untrusted
  (is (= :worker/candidate-exception
         (:error/type (error-data #(run-source "(ns plugin) (throw (Exception. \"load failure\"))")))))
  (is (= :worker/candidate-exception
         (:error/type (error-data #(run-source "(ns plugin) (spit \"/package/plugin.clj\" \"overwrite\") (defn check [_] {:violations []})")))))
  (is (= :worker/protocol
         (:error/type (error-data #(run-source "(ns plugin) (defn check [_] (.println System/out \"{}\") {:violations []})"))))))

(deftest candidate-diagnostics-are-useful-bounded-and-untrusted
  (let [error (error-data #(run-source "(ns plugin)\n(defn check ["))
        diagnostic (:diagnostic error)]
    (is (= :worker/candidate-exception (:error/type error)))
    (is (= "load" (:phase diagnostic)))
    (is (some #(pos-int? (:line %)) (:causes diagnostic)))
    (is (re-find #"EOF while reading" (pr-str (:causes diagnostic)))))
  (let [error (error-data #(run-source "(ns plugin) (defn check [_] (throw (Exception. (apply str (repeat 10000 \"x\")))))"))
        diagnostic (:diagnostic error)]
    (is (= "invoke" (:phase diagnostic)))
    (is (= 768 (count (get-in diagnostic [:causes 0 :message]))))
    (is (<= 1 (count (:causes diagnostic)) 3)))
  (is (= :worker/protocol
         (:error/type
          (error-data
           #(run-source
             "(ns plugin) (defn check [_] (.println System/out \"{\\\"protocol\\\":1,\\\"request-id\\\":\\\"worker-test/1\\\",\\\"status\\\":\\\"error\\\",\\\"error\\\":\\\"candidate-exception\\\",\\\"diagnostic\\\":{\\\"phase\\\":\\\"accepted\\\",\\\"causes\\\":[]}}\") (System/exit 0))"))))))

(deftest execution-is-bounded-at-load-and-entry
  (is (= :worker/timeout
         (:error/type (error-data #(run-source "(ns plugin) (while true)" {:worker-timeout-ms 4000} {})))))
  (is (= :worker/output-limit
         (:error/type (error-data #(run-source "(ns plugin) (defn check [_] (dotimes [_ 300000] (println \"lots of output\")) {:violations []})" {} {})))))
  (let [cancelled (atom false)
        started (System/nanoTime)]
    (is (= :worker/cancelled
           (:error/type
            (error-data #(run-source "(ns plugin) (defn check [_] (while true))" {}
                                     {:cancelled? (fn [] (or @cancelled
                                                           (> (- (System/nanoTime) started) 2500000000)))})))))))

(deftest host-files-credentials-and-network-are-not-visible
  (let [sentinel (files/write-new! (.resolve (temp-dir) "private-sentinel") "dummy-secret")
        source
        (str "(ns plugin) (defn check [_] (let [bad (concat "
             "(when (.exists (java.io.File. " (pr-str (str sentinel)) ")) [\"host-sentinel\"]) "
             "(when (.exists (java.io.File. \"/home\")) [\"home\"]) (when (.exists (java.io.File. \"/run/user\")) [\"runtime-sockets\"]) (when (.exists (java.io.File. \"/var/run/docker.sock\")) [\"docker\"]) (when (System/getenv \"DEEPSEEK_API_KEY\") [\"credential\"]) (try (with-open [s (java.net.Socket.)] (.connect s (java.net.InetSocketAddress. \"1.1.1.1\" 443) 200) [\"network\"]) (catch Exception _ [])))] {:violations [] :errors (mapv (fn [x] {:code x :file \"probe\"}) bad)}))")
        r (assoc-in @runtime [:environment "DEEPSEEK_API_KEY"] "integration-test-dummy-value")]
    (is (= {:violations [] :errors []} (:value (run-source r source {} {}))))))

(deftest total-memory-and-task-exhaustion-are-contained
  (let [child-code "(let [xs (mapv (fn [_] (byte-array 67108864)) (range 6))] (Thread/sleep 60000) (count xs))"
        source (str "(ns plugin) (defn check [_] (dotimes [_ 2] "
                    "(.start (ProcessBuilder. (into-array String "
                    (pr-str ["/runtime/jre/bin/java" "-Xmx448m" "-XX:+UseSerialGC" "-XX:ActiveProcessorCount=1"
                             "-cp" "/runtime/0.jar:/runtime/1.jar:/runtime/2.jar:/runtime/3.jar"
                             "clojure.main" "-e" child-code])
                    ")))) (Thread/sleep 60000) {:violations []})")
        memory-error (error-data #(run-source source))]
    (is (= :worker/exit (:error/type memory-error)) (pr-str memory-error))
    (is (< (:elapsed-ms memory-error) 15000)))
  ;; Some JVMs write a native-thread exhaustion warning to stdout. That also
  ;; fails closed at framing validation instead of accepting a partial result.
  (is (contains? #{:worker/candidate-exception :worker/protocol}
                 (:error/type
                  (error-data #(run-source "(ns plugin) (defn check [_] (dotimes [_ 1000] (doto (Thread. ^Runnable (fn [] (Thread/sleep 60000))) (.setDaemon true) (.start))) {:violations []})"))))))

(deftest a-successful-call-reaps-surviving-children
  (let [source "(ns plugin) (defn check [_] (.start (ProcessBuilder. (into-array String [\"/runtime/jre/bin/java\" \"-Xmx64m\" \"-XX:ActiveProcessorCount=1\" \"-cp\" \"/runtime/0.jar:/runtime/1.jar:/runtime/2.jar:/runtime/3.jar\" \"clojure.main\" \"-e\" \"(Thread/sleep 60000)\"]))) {:violations []})"
        result (run-source source)
        status (process/run! {:argv ["/usr/bin/systemctl" "--user" "show" (:unit result)
                                      "--property=ActiveState" "--value"]
                              :environment (:environment @runtime) :timeout-ms 3000 :output-bytes 4096})]
    (is (= {:violations []} (:value result)))
    (is (not (#{"active\n" "activating\n" "deactivating\n"} (:stdout status))))))
