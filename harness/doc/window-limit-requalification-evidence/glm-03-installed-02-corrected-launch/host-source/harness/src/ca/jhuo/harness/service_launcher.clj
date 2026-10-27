(ns ca.jhuo.harness.service-launcher
  "Strip the service manager's ambient environment before starting an MCP child."
  (:require [clojure.string :as str]))

(defn -main [names & argv]
  (let [allowed (str/split names #",")
        environment (into {} (keep (fn [name] (when-let [value (System/getenv name)] [name value]))) allowed)
        builder (doto (ProcessBuilder. ^java.util.List (vec argv)) (.inheritIO))]
    (.clear (.environment builder))
    (.putAll (.environment builder) environment)
    (let [child (.start builder)]
      (System/exit (.waitFor child)))))
