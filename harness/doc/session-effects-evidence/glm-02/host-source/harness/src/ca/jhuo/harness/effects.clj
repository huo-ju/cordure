(ns ca.jhuo.harness.effects
  "Host grants are independent of a package's effect declarations."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.effect-http :as http]
            [clojure.set :as set]))

(defn configure! [options]
  (when-not (and (map? options) (every? #{:allow-tools :http} (keys options))
                 (vector? (:allow-tools options))
                 (every? contracts/effect-tools (:allow-tools options))
                 (= (count (:allow-tools options)) (count (distinct (:allow-tools options)))))
    (throw (ex-info "Invalid effect grants" {:error/type :effect/config})))
  (cond-> (assoc options :allow-tools (vec (sort (:allow-tools options))))
    (:http options) (assoc :http (http/configure! (:http options)))))

(defn authorize! [config bundle declarations]
  (let [tools (get-in bundle [:runtime :root :harness/tools])]
    (when-not (and (set/subset? (set declarations) (set (:allow-tools config)))
                   (every? #(and (contains? contracts/effect-tools %) (get tools %)
                                  (nil? (:package-id (get tools %)))) declarations))
      (throw (ex-info "Package effects exceed available host grants" {:error/type :effect/denied}))))
  true)

(defn public-grants [config bundle]
  {:allow-tools (or (:allow-tools config) [])
   :http (when-let [http (:http config)]
           (update http :origins #(into {} (map (fn [[origin grant]] [origin (dissoc grant :credential)])) %)))
   :tools (select-keys (get-in bundle [:runtime :root :harness/tools]) (:allow-tools config))})
