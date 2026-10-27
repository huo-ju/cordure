(ns ca.jhuo.harness.containment
  "Small Linux process-group boundary shared by checker and coding adapters."
  (:require [ca.jhuo.harness.process :as process]
            [clojure.string :as str]))

(defn launcher-environment []
  (into {"PATH" "/usr/bin:/bin"}
        (keep (fn [k] (when-let [v (System/getenv k)] [k v])))
        ["XDG_RUNTIME_DIR" "DBUS_SESSION_BUS_ADDRESS"]))

(defn service-args [unit {:keys [memory-bytes tasks cpu-percent file-bytes open-files] :or {open-files 64}} timeout-ms]
  ["/usr/bin/systemd-run" "--user" "--quiet" "--wait" "--pipe" "--collect" "--expand-environment=no"
   "--service-type=exec" (str "--unit=" unit)
   "--property=KillMode=control-group" "--property=TimeoutStopSec=1s"
   "--property=MemorySwapMax=0" "--property=OOMPolicy=kill"
   (str "--property=MemoryMax=" memory-bytes)
   (str "--property=TasksMax=" tasks)
   (str "--property=CPUQuota=" cpu-percent "%")
   (str "--property=RuntimeMaxSec=" (if timeout-ms (max 1.0 (/ timeout-ms 1000.0)) "infinity"))
   (str "--property=LimitNOFILE=" open-files) "--property=LimitCORE=0"
   (str "--property=LimitFSIZE=" file-bytes) "--"])

(defn stop! [unit environment]
  (process/run! {:argv ["/usr/bin/systemctl" "--user" "kill" "--signal=KILL" unit]
                 :environment environment :timeout-ms 3000 :output-bytes 4096}))

(defn ensure-stopped! [unit environment]
  (stop! unit environment)
  (let [deadline (+ (System/currentTimeMillis) 5000)]
    (loop []
      (let [r (process/run! {:argv ["/usr/bin/systemctl" "--user" "show" unit "--property=ActiveState" "--value"]
                             :environment environment :timeout-ms 1000 :output-bytes 4096})
            state (str/trim (:stdout r))]
        (cond
          (and (= :exited (:status r)) (or (#{"inactive" "failed"} state)
                                          (and (#{3 4} (:exit r)) (empty? state)))) true
          (>= (System/currentTimeMillis) deadline)
          (throw (ex-info "Cannot confirm command group has stopped" {:error/type :command/recovery-stop :status state}))
          :else (do (Thread/sleep 25) (recur)))))))
