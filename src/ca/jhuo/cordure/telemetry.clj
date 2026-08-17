(ns ca.jhuo.cordure.telemetry
  "Non-semantic timing and size observations kept outside Kernel State.")

(defrecord Telemetry [samples counters])

(defn telemetry [] (->Telemetry (atom {}) (atom {})))

(def ^:dynamic *telemetry* nil)

(defn observe!
  ([metric value] (observe! *telemetry* metric value))
  ([registry metric value]
   (when registry
     (swap! (:samples registry) update metric
            (fn [{:keys [count total min max] :as prior}]
              (let [count (or count 0) total (or total 0)]
                (assoc prior :count (inc count) :total (+ total value)
                       :min (if (nil? min) value (clojure.core/min min value))
                       :max (if (nil? max) value (clojure.core/max max value))
                       :last value)))))
   value))

(defn increment!
  ([metric] (increment! *telemetry* metric 1))
  ([registry metric amount]
   (when registry (swap! (:counters registry) update metric (fnil + 0) amount))))

(defn measure
  ([metric f] (measure *telemetry* metric f))
  ([registry metric f]
   (let [started (System/nanoTime)]
     (try (f)
          (finally
            (observe! registry metric (- (System/nanoTime) started)))))))

(defn snapshot [registry]
  (when registry
    {:timers (into {}
                   (map (fn [[metric sample]]
                          [metric (assoc sample
                                         :unit :nanoseconds
                                         :mean (when (pos? (:count sample))
                                                 (/ (:total sample)
                                                    (:count sample))))]))
                   @(:samples registry))
     :counters @(:counters registry)}))

(defmacro with-telemetry [registry & body]
  `(binding [*telemetry* ~registry] ~@body))
