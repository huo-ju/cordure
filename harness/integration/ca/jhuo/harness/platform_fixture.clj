(ns ca.jhuo.harness.platform-fixture
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption OpenOption StandardOpenOption]))

(defn- present? [path] (Files/exists path (make-array LinkOption 0)))

(defn model [root]
  {:plugin/id :test/platform :program seed/empty-program :handlers {}
   :contributions {:model {:target :harness/models :value {:key :test :value {:adapter :test/platform}}}}
   :adapters
   {:test/platform
    (fn [{:keys [command context]}]
      (let [task (:content (first (filter #(= :user (:role %)) (:messages command))))
            results (filterv #(= :tool (:role %)) (:messages command))
            call (fn [tool arguments] {:type :tool-call :tool tool :call/id (str "fixture-" (count results)) :arguments arguments})]
        (Files/write (.resolve root "model-calls.edn")
                     (files/utf8 (str (files/encode {:task task :request/id (:request/id command) :results (count results)}) "\n"))
                     (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/APPEND]))
        (case task
          "child-write"
          (case (count results)
            0 (call "read" {:path "input.txt"})
            1 (call "write" {:path "output.txt" :expected_version "absent"
                             :content (str "child: " (str/join "\n" (map :text (get-in results [0 :content :lines]))))})
            2 (call "write" {:path "input.txt" :expected_version (get-in results [0 :content :version]) :content "child changed"})
            3 (call "read" {:path "../private.txt"})
            4 (call "agent_start" {:profile "editor" :task "must not recurse"})
            {:type :final :content (apply str (repeat 3000 "child reply λ\n"))})
          "child-wait"
          (do
            (Files/write (.resolve root "child-started") (files/utf8 "started")
                         (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/TRUNCATE_EXISTING]))
            (loop []
              (driver/check-context! context)
              (when-not (present? (.resolve root "release-child")) (Thread/sleep 5) (recur)))
            {:type :final :content "child resumed"})
          {:type :final :content (str "echo: " task)})))}})

(defn config [root]
  (let [workspace (files/mkdirs! (.resolve root "workspace")) mcp (files/mkdirs! (.resolve root "mcp"))]
    (when-not (present? (.resolve workspace "input.txt")) (files/write-new! (.resolve workspace "input.txt") "parent input"))
    (when-not (present? (.resolve workspace "private.txt")) (files/write-new! (.resolve workspace "private.txt") "parent private"))
    {:directory (str (.resolve root "store")) :workspace (str workspace) :coding {}
     :effects {:allow-tools ["read" "write"]} :model-plugin (model root) :model-build-id "platform-fixture-v1"
     :platform
     {:services {:declarations [{:id "mcp" :type "mcp"
                                :spec {:transport "stdio" :directory (str mcp)
                                       :argv ["/usr/bin/python3" (str (.toAbsolutePath (files/path "integration/fixtures/mcp_server.py"))) (str mcp) "--linger"]}}]
                 :grants {"mcp" {:tools ["echo" "sleep" "drop"]}}}
      :jobs {:max-running 1 :max-queued 1
             :profiles {"slow" {:argv ["/bin/sh" "-c" "printf 'started\\n'; sleep 60; printf 'ended\\n'"]}
                        "fast" {:argv ["/bin/sh" "-c" "printf 'one\\ntwo\\n'; printf 'err\\n' >&2"]}
                        "marker" {:argv ["/bin/sh" "-c" "printf queued > queued-effect.txt"]}
                        "crash-writer" {:argv ["/bin/sh" "-c" "printf 'effect\\n' >> effects.txt; printf 'started\\n'; sleep 60; printf 'after\\n' >> effects.txt"]}}}
      :agents {:profiles {"editor" {:instructions "Read the snapshot and produce output.txt."
                                   :input-paths ["input.txt"] :output-paths ["output.txt"]
                                   :coding? true :effects ["read" "write"]}}}}}))

(defn open! [directory] (app/open! (config (files/path directory))))
