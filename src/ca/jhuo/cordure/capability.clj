(ns ca.jhuo.cordure.capability
  "Fine-grained Grant constraint enforcement for mediated boundary operations."
  (:require [clojure.string :as str]))

(defn- safe-relative-path? [path]
  (and (sequential? path)
       (every? #(and (string? %)
                     (not (str/includes? % ".."))
                     (not (str/starts-with? % "/"))) path)))

(defn constraint-errors [intent grant]
  (let [constraints (:constraints grant)
        operation (:operation intent)
        payload (:payload intent)
        workspace (:workspace payload)
        domain (:domain payload)
        path (:path payload)]
    (vec
     (concat
      (when (and (= "workspace" (namespace operation))
                 path (not (safe-relative-path? path)))
        [{:constraint :path/traversal :path path}])
      (when (and (contains? #{:workspace/write :workspace/delete} operation)
                 (contains? constraints :write-roots)
                 (not (contains? (:write-roots constraints) workspace)))
        [{:constraint :workspace/write-root :workspace workspace}])
      (when (and (= :workspace/read operation)
                 (contains? constraints :read-roots)
                 (not (contains? (:read-roots constraints) workspace)))
        [{:constraint :workspace/read-root :workspace workspace}])
      (when (and (= "network" (namespace operation))
                 (contains? constraints :network-domains)
                 (not (contains? (:network-domains constraints) domain)))
        [{:constraint :network/domain :domain domain}])
      (when (and (= "secret" (namespace operation))
                 (contains? constraints :secret-scopes)
                 (not (contains? (:secret-scopes constraints)
                                 (get-in payload [:secret/ref :required-scope]))))
        [{:constraint :secret/scope}])))))

(defn authorize-constraints! [intent grant]
  (when-let [errors (seq (constraint-errors intent grant))]
    (throw (ex-info "Intent violates Grant constraints"
                    {:error/type :capability/constraint-violation
                     :errors (vec errors)})))
  :authorized)
