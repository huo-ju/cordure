(ns ca.jhuo.harness.workbench-live
  "Prepare a real-provider workbench exercise and independently grade its code."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-grader :as grader]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.platform-services-live :as platform-live]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.session-effects-live :as effects-live]
            [clojure.data.json :as json])
  (:import [java.nio.file Files LinkOption]))

(def coding-task
  (str "Fix report.py's summarize(text) for this small expense report project. "
       "Read the project instructions and tests. Parse CSV with columns category,amount; trim categories, "
       "ignore entirely blank rows, combine duplicate categories, and use decimal arithmetic. "
       "Return a dictionary of category -> two-decimal-place string, sorted by category. "
       "Negative amounts are valid. Missing categories, malformed/non-finite amounts and wrong headers must raise ValueError. "
       "Preserve the existing CLI: read the named CSV file and print one JSON object. "
       "Run the supplied tests with /usr/bin/python3 -B -m unittest -v. "
       "Only edit report.py; do not edit the tests, instructions or inputs. Report the actual test results. "
       "There is no model-request, candidate, task-time or model-time budget; execution containment remains enabled."))

(def initial-source
  "import csv, io, json, sys\n\ndef summarize(text):\n    rows = csv.DictReader(io.StringIO(text))\n    return {row['category']: str(int(float(row['amount']))) for row in rows}\n\nif __name__ == '__main__':\n    with open(sys.argv[1], encoding='utf-8') as source:\n        print(json.dumps(summarize(source.read()), ensure_ascii=False))\n")

(def public-tests
  "import unittest\nfrom report import summarize\n\nclass ReportTest(unittest.TestCase):\n    def test_sum(self):\n        self.assertEqual({'food': '0.30'}, summarize('category,amount\\nfood,0.10\\n food ,0.20\\n'))\n    def test_sorted(self):\n        result = summarize('category,amount\\nz,3.25\\na,-1.00\\nz,-0.25\\n')\n        self.assertEqual(['a', 'z'], list(result))\n        self.assertEqual({'a': '-1.00', 'z': '3.00'}, result)\n    def test_blank(self):\n        self.assertEqual({}, summarize('category,amount\\n\\n,\\n'))\n    def test_invalid(self):\n        for text in ['category,amount\\n,3\\n', 'category,amount\\na,nope\\n', 'name,value\\na,3\\n']:\n            with self.assertRaises(ValueError): summarize(text)\n")

(def independent-check
  "import sys\nsys.path.insert(0, '.')\nfrom report import summarize\nchecks = [\n ('category,amount\\n中文,7.20\\n中文,-2.05\\n', {'中文':'5.15'}),\n ('category,amount\\na,0.10\\na,0.20\\na,0.70\\n', {'a':'1.00'}),\n ('category,amount\\nz,1\\n a ,2.50\\n', {'a':'2.50','z':'1.00'}),\n ('category,amount\\n   ,   \\n\\n', {}),\n]\nfor text, expected in checks:\n    actual = summarize(text)\n    assert actual == expected, (text, actual, expected)\n    assert list(actual) == sorted(actual), actual\nfor bad in ['category,amount\\na,NaN\\n', 'category,amount\\na,Infinity\\n', 'category,amount\\na,-Infinity\\n', 'category,amount\\na,\\n', 'category,amount\\n,1\\n', 'category,wrong\\na,1\\n']:\n    try: summarize(bad)\n    except ValueError: pass\n    else: raise AssertionError(('accepted invalid data', bad))\nprint('Independent checks passed: 10 cases')\n")

(defn- path [root relative] (.resolve (files/path root) relative))
(def cli-check
  "import json, os, subprocess, sys, tempfile\nwith tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', suffix='.csv', delete=False) as source:\n    source.write('category,amount\\n中文,0.10\\n中文,0.20\\ntravel,-2.50\\n')\n    name = source.name\ntry:\n    result = subprocess.run([sys.executable, '-B', 'report.py', name], capture_output=True, text=True)\n    assert result.returncode == 0, result.stderr\n    assert json.loads(result.stdout) == {'travel': '-2.50', '中文': '0.30'}, result.stdout\nfinally:\n    os.unlink(name)\nprint('CLI check passed')\n")

(defn- write-json! [root name value]
  (fixture/write! root name (json/write-str (schema/json-value value) :escape-slash false)))

(defn prepare! [directory configuration]
  (when (Files/exists (files/path directory) (make-array LinkOption 0))
    (throw (ex-info "Choose a fresh acceptance directory" {:error/type :acceptance/existing})))
  (let [root (.toRealPath (files/mkdirs! directory) (make-array LinkOption 0))
        workspace (files/mkdirs! (path root "workspace"))
        service (files/mkdirs! (path root "service"))
        provider (assoc (:provider (files/decode (files/read-bounded configuration 65536))) :stream true)
        repository (.toRealPath (files/path "..") (make-array LinkOption 0))
        _ (when (contains? provider :max-tokens)
            (throw (ex-info "Live acceptance must not impose max_tokens" {:error/type :acceptance/budget})))
        config {:directory (str (path root "store")) :workspace (str workspace)
                :provider provider :coding {} :limits effects-live/limits
                :effects {:allow-tools ["read" "write" "exec"]}
                :context {:trigger-bytes 65536 :recent-bytes 16384 :summary-bytes 4096 :summary-input-bytes 16384}
                :platform
                {:services {:declarations [{:id "fixture" :type "mcp"
                                            :spec {:transport "stdio" :directory (str service)
                                                   :argv ["/usr/bin/python3"
                                                          (str (path repository "harness/integration/fixtures/mcp_server.py"))
                                                          (str service)]}}]
                            :grants {"fixture" {:tools ["echo"]}}}
                 :jobs {:profiles {"checksum" {:argv ["/usr/bin/sha256sum" "input.txt"]}}}
                 :agents {:profiles {"summarizer" {:instructions "Read input.txt, count and sum its integer rows, then write the requested summary.txt."
                                                   :input-paths ["input.txt"] :output-paths ["summary.txt"]
                                                   :coding? true :effects ["read" "write"]}}}}}]
    (fixture/write! workspace "report.py" initial-source)
    (fixture/write! workspace "test_report.py" public-tests)
    (fixture/write! workspace "AGENTS.md" "Only report.py may be changed by the coding task. Keep all input files, tests and these instructions unchanged. Workflow outputs may be created when requested.\n")
    (fixture/write! workspace "build-input.txt" " Zulu \nalpha\n\n BETA\nAlpha\n")
    (fixture/write! workspace "reuse-input.txt" "Kiwi\nAPPLE\n kiwi \nλ\n\n")
    (fixture/write! workspace "input.txt" "7\n11\n23\n")
    (fixture/write! root "config.edn" (files/encode config))
    (write-json! root "protocol.json"
                 {:kind "workbench-real-provider" :host-build-id (app/host-build-id "openai-compatible-v1")
                  :tasks {:coding coding-task :build effects-live/build-task :reuse effects-live/reuse-task
                          :platform platform-live/task}
                  :holdouts effects-live/holdouts :limits effects-live/limits
                  :provider (select-keys provider [:kind :model :stream])
                  :workspace-before (fixture/manifest workspace)})
    (prn {:status :prepared :directory (str root)})))

(defn grade! [root]
  (let [workspace (path root "workspace")
        public (grader/sandbox! workspace [] ["/usr/bin/python3" "-B" "-m" "unittest" "-v"])
        hidden (grader/sandbox! workspace [] ["/usr/bin/python3" "-B" "-"] independent-check)
        cli (grader/sandbox! workspace [] ["/usr/bin/python3" "-B" "-"] cli-check)
        result {:public public :independent hidden :cli cli
                :passed? (and (= :exited (:status public) (:status hidden) (:status cli))
                              (= 0 (:exit public) (:exit hidden) (:exit cli))
                              (= public-tests (slurp (str (path workspace "test_report.py")))))}]
    (write-json! root "coding-grade.json" result)
    (prn (select-keys result [:passed?]))
    (when-not (:passed? result) (System/exit 1))))

(defn -main [action directory & [configuration]]
  (case action "prepare" (prepare! directory configuration) "grade" (grade! directory))
  (shutdown-agents))
