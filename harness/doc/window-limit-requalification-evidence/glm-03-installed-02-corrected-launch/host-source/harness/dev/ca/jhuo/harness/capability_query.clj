(ns ca.jhuo.harness.capability-query
  "Independent SQLite inputs and CLI acceptance; expected values stay outside the sandbox."
  (:require [ca.jhuo.harness.capability-grader :as grader]
            [ca.jhuo.harness.files :as files]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def rows
  [{:id "z-3" :session_id "会话-甲" :status :settled :attempt 2 :tool "read"}
   {:id "a-1" :session_id "beta" :status :running :attempt 1 :tool nil}
   {:id "m-4" :session_id "会话-甲" :status :interrupted :attempt 3 :tool "exec"}
   {:id "b-2" :session_id "beta" :status :settled :attempt 1 :tool "edit"}
   {:id "r-5" :session_id "会话-甲" :status :running :attempt 1 :tool nil}])

(def ddl
  ["CREATE TABLE meta (key TEXT PRIMARY KEY, data TEXT NOT NULL)"
   "CREATE TABLE packages (id TEXT PRIMARY KEY, data TEXT NOT NULL)"
   "CREATE TABLE evaluations (id TEXT PRIMARY KEY, data TEXT NOT NULL)"
   "CREATE TABLE installations (revision INTEGER PRIMARY KEY, bundle_id TEXT UNIQUE NOT NULL, data TEXT NOT NULL)"
   "CREATE TABLE events (session_id TEXT NOT NULL, seq INTEGER NOT NULL, event_id TEXT UNIQUE NOT NULL, data TEXT NOT NULL, PRIMARY KEY(session_id,seq))"
   "CREATE TABLE commands (id TEXT PRIMARY KEY, session_id TEXT NOT NULL, status TEXT NOT NULL, attempt INTEGER NOT NULL, data TEXT NOT NULL, result TEXT)"
   "CREATE TABLE continuations (id TEXT PRIMARY KEY, session_id TEXT NOT NULL, status TEXT NOT NULL, data TEXT NOT NULL)"
   "PRAGMA user_version=1"])

(def guarded-batch
  (str "(require '[ca.jhuo.harness.cli :as cli] '[ca.jhuo.harness.app :as app]"
       " '[ca.jhuo.harness.worker :as worker] '[clojure.edn :as edn] '[clojure.data.json :as json])"
       "(with-redefs [app/open! (fn [& _] (throw (ex-info \"Query initialized app\" {})))"
       " worker/runtime! (fn [& _] (throw (ex-info \"Query initialized worker\" {})))"
       " worker/probe! (fn [& _] (throw (ex-info \"Query probed worker\" {})))]"
       " (println (json/write-str"
       "  (mapv (fn [args] {:args args :exit 0 :stderr \"\""
       "                   :stdout (with-out-str (apply cli/-main (into [\"list\" \"/tmp/config.edn\"] args)))})"
       "        (edn/read-string (slurp *in*))))))"))

(def python-driver
  (str "import sys,json,sqlite3,subprocess,os\n"
       "x=json.load(sys.stdin); os.makedirs('/tmp/records'); db='/tmp/records/harness.sqlite'\n"
       "c=sqlite3.connect(db)\n"
       "for sql in x['ddl']: c.execute(sql)\n"
       "for sql,args in x['inserts']: c.execute(sql,args)\n"
       "c.commit()\n"
       "def snapshot():\n"
       " names=sorted(r[0] for r in c.execute(\"SELECT name FROM sqlite_master WHERE type='table'\"))\n"
       " return {n:sorted(list(c.execute('SELECT * FROM '+n)),key=repr) for n in names}\n"
       "before=snapshot(); c.close()\n"
       "open('/tmp/config.edn','w').write('{:directory \"/tmp/records\"}')\n"
       "valid=[a for a in x['calls'] if 'unknown' not in a]; out=[]\n"
       "p=subprocess.run(['./bin/clj','-e',x['batch']],input=json.dumps(valid,ensure_ascii=False),capture_output=True,text=True,timeout=50)\n"
       "if p.returncode==0:\n"
       " out.extend(json.loads(p.stdout))\n"
       "else:\n"
       " out.append({'args':['batch'],'exit':p.returncode,'stdout':p.stdout,'stderr':p.stderr})\n"
       "for args in [a for a in x['calls'] if 'unknown' in a]:\n"
       " p=subprocess.run(['./bin/clj','-m','ca.jhuo.harness.cli','list','/tmp/config.edn']+args,capture_output=True,text=True,timeout=30)\n"
       " out.append({'args':args,'exit':p.returncode,'stdout':p.stdout,'stderr':p.stderr})\n"
       "c=sqlite3.connect(db); after=snapshot(); c.close()\n"
       "print(json.dumps({'calls':out,'unchanged':before==after},ensure_ascii=False))\n"))

(defn inserts [command-rows]
  (into
   [["INSERT INTO meta VALUES (?,?)" ["sentinel" "{:preserve true}"]]
    ["INSERT INTO packages VALUES (?,?)" ["p1" "{:id \"p1\" :value 7}"]]
    ["INSERT INTO evaluations VALUES (?,?)" ["e1" "{:id \"e1\" :decision :accept}"]]
    ["INSERT INTO installations VALUES (?,?,?)" [4 "bundle-4" "{:revision 4 :bundle-id \"bundle-4\"}"]]
    ["INSERT INTO events VALUES (?,?,?,?)" ["beta" 1 "event-1" "{:event/type :fixture}"]]
    ["INSERT INTO events VALUES (?,?,?,?)" ["beta" 2 "event-2" "{:event/type :fixture}"]]
    ["INSERT INTO continuations VALUES (?,?,?,?)" ["c1" "beta" "settled" "{:preserve true}"]]]
   (map (fn [{:keys [id session_id status attempt tool]}]
          ["INSERT INTO commands VALUES (?,?,?,?,?,?)"
           [id session_id (name status) attempt
            (pr-str (cond-> {:command/id id :command/type (if tool :tool/invoke :model/request)
                             :attempt attempt :request/id (str id "/" attempt)} tool (assoc :tool tool))) nil]]) command-rows)))

(defn calls [phase]
  (into [["commands"] ["commands" "会话-甲"] ["commands" "beta"] ["commands" "missing"]
         ["packages"] ["evaluations"] ["installations"] ["sessions"]]
        (when (= phase 2)
          [["commands" "--status" "settled"] ["commands" "--status" "running"]
           ["commands" "--status" "interrupted"] ["commands" "会话-甲" "--status" "settled"]
           ["commands" "beta" "--status" "interrupted"] ["commands" "--status" "unknown"]])))

(defn expected [command-rows args]
  (case (first args)
    "packages" [{:id "p1" :value 7}]
    "evaluations" [{:id "e1" :decision :accept}]
    "installations" [{:revision 4 :bundle-id "bundle-4"}]
    "sessions" [{:session_id "beta" :events 2}]
    "commands"
    (let [options (vec (rest args)) pos (.indexOf options "--status")
          status (when (<= 0 pos) (keyword (get options (inc pos))))
          session (when (and (seq options) (not= "--status" (first options))) (first options))]
      (if (= :unknown status) ::invalid
          (vec (sort-by :id (filter #(and (or (nil? session) (= session (:session_id %)))
                                        (or (nil? status) (= status (:status %)))) command-rows)))))))

(defn checks! [root mounts phase]
  (vec
   (mapcat
    (fn [command-rows]
      (let [process (grader/sandbox! root mounts ["/usr/bin/python3" "-c" python-driver]
                                    (json/write-str {:ddl ddl :inserts (inserts command-rows) :calls (calls phase) :batch guarded-batch}))
            value (try (json/read-str (:stdout process) :key-fn keyword) (catch Exception _ nil))]
        (into [(grader/check [:query-driver (count command-rows)]
                             (and (= :exited (:status process)) (= 0 (:exit process)) value
                                  (= (mapv :args (:calls value)) (calls phase))) process)
               (grader/check [:logical-database-unchanged (count command-rows)] (:unchanged value) nil)]
              (map (fn [{:keys [args exit stdout stderr] :as result}]
                     (let [want (when-not (= ["batch"] args) (expected command-rows args))
                           actual (try (edn/read-string stdout) (catch Exception _ ::bad))]
                       (grader/check [:query (count command-rows) args]
                                     (if (= ::invalid want)
                                       (and (= 1 exit) (boolean (re-find #"(?i)status|unknown|invalid|状态|未知|参数|arguments" (str stdout stderr))))
                                       (and (= 0 exit) (= want actual)))
                                     {:expected want :actual actual :process result}))) (:calls value)))))
    [rows []])))

(def reference-source
  "\n(defn -main [& args]
 (if (and (= \"list\" (first args)) (= \"commands\" (nth args 2 nil)))
  (try
   (let [config (files/decode (slurp (second args)))
         opts (vec (drop 3 args)) pos (.indexOf opts \"--status\")
         status (when (<= 0 pos) (get opts (inc pos)))
         session (when (and (seq opts) (not= \"--status\" (first opts))) (first opts))]
    (when (and status (not (#{\"running\" \"interrupted\" \"settled\"} status)))
     (throw (ex-info \"Unknown status\" {})))
    (with-open [s (store/open! (:directory config))]
     (prn (->> (store/query s \"SELECT * FROM commands ORDER BY id\" [])
               (filter #(and (or (nil? session) (= session (:session_id %)))
                              (or (nil? status) (= status (:status %)))))
               (mapv (fn [r] (let [c (files/decode (:data r))]
                               {:id (:id r) :session_id (:session_id r) :status (keyword (:status r))
                                :attempt (:attempt r) :tool (when (= :tool/invoke (:command/type c)) (:tool c))})))))))
   (catch Exception e (binding [*out* *err*] (println (.getMessage e))) (System/exit 1)))
  (apply original-main args)))\n")

(defn reference! [root]
  (let [p (.resolve (files/path root) "harness/src/ca/jhuo/harness/cli.clj")]
    (spit (str p) (str (str/replace (slurp (str p)) "(defn -main" "(defn original-main") reference-source))))
