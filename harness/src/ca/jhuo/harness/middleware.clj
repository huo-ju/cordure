(ns ca.jhuo.harness.middleware
  "Ordered preparation and around callbacks over a captured HarnessBundle."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [clojure.data.json :as json]))

(defn layers [bundle command]
  (filter #(= (:command/type command) (:command/type %))
          (get-in bundle [:runtime :root :harness/middleware])))

(defn- validate-patch! [patch allowed]
  (when-not (and (map? patch)
                 (every? allowed (keys patch))
                 (or (not (contains? patch :system)) (string? (:system patch)))
                 (or (not (contains? patch :messages))
                     (and (vector? (:messages patch))
                          (every? #(and (map? %) (or (keyword? (:role %)) (string? (:role %))))
                                  (:messages patch)))))
    (throw (ex-info "Middleware preparation returned an invalid request patch"
                    {:error/type :middleware/invalid-patch})))
  ;; Tool arguments can be any JSON value accepted by the tool's input schema.
  (schema/json-value patch)
  patch)

(defn prepare [bundle command]
  (if-let [prepares (seq (keep :prepare (layers bundle command)))]
    (let [model? (= :model/request (:command/type command))
          allowed (if model? #{:system :messages} #{:arguments})
          limit (get contracts/limits (if model? :model-input-bytes :worker-input-bytes))
          handlers (:handler-registry (runtime/runtime-view bundle))
          prepared (reduce (fn [current key]
                             (merge current (validate-patch! ((get handlers key) current) allowed)))
                           command
                           prepares)
          input (if model? (select-keys prepared allowed) (:arguments prepared))]
      (when (> (alength (files/utf8 (json/write-str (schema/json-value input)))) limit)
        (throw (ex-info "Middleware preparation exceeds the input limit"
                        {:error/type (if model? :model/input-limit :worker/input-limit)})))
      prepared)
    command))

(defn- run-layer [around command proceed]
  (let [state (atom :available)
        finished (promise)
        next! (fn []
                (when-not (compare-and-set! state :available :claimed)
                  (throw (if (= :closed @state)
                           (ex-info "Middleware next() called after its callback returned"
                                    {:error/type :middleware/next-closed})
                           (ex-info "Middleware next() called multiple times"
                                    {:error/type :middleware/next-already-called}))))
                (try (proceed)
                     (finally (deliver finished true))))]
    (try
      (around {:command command} next!)
      (finally
        ;; A claimant may have delegated on another thread. Finish the claimed
        ;; call before returning to the Driver so it can settle the effect.
        (when-not (compare-and-set! state :available :closed)
          @finished)))))

(defn execute!
  [registry chain command check-open! run-effect! invoke!]
  (let [activation (atom nil)
        invoke (fn []
                 (let [result (run-effect! invoke!)]
                   (when (instance? ca.jhuo.harness.protocol.ActivationResult result)
                     (reset! activation result))
                   result))
        wrapped (reduce (fn [proceed {:keys [adapter]}]
                          #(do (check-open!)
                               (run-layer (get registry adapter) command proceed)))
                        invoke
                        (reverse chain))]
    (try
      (let [result (wrapped)]
        (cond
          @activation @activation
          (instance? ca.jhuo.harness.protocol.ActivationResult result)
          (throw (ex-info "Middleware cannot create an activation receipt"
                          {:error/type :middleware/invalid-activation}))
          :else result))
      ;; The adapter has already settled its command and committed activation.
      (catch Exception e (or @activation (throw e))))))
