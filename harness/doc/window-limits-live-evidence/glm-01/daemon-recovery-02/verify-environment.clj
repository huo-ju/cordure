(require '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.coding :as coding]
         '[ca.jhuo.harness.context :as context]
         '[ca.jhuo.harness.effects :as effects]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[ca.jhuo.harness.worker :as worker]
         '[clojure.data.json :as json]
         '[clojure.java.io :as io])
(import '[java.sql DriverManager] '[java.nio.file LinkOption])
(Class/forName "org.sqlite.JDBC")
(let [[root output] *command-line-args*
      protocol (files/decode (slurp (io/file root "protocol.edn")))
      options (:host-config protocol)]
  (with-open [db (DriverManager/getConnection (str "jdbc:sqlite:file:" (.getAbsolutePath (io/file root "store/harness.sqlite")) "?mode=ro"))]
    (let [s {:db db :mutex (Object.)}
          installation (store/active-installation s)
          saved (:config installation)
          config (cond-> {:workspace (str (.toRealPath (files/path (:workspace options)) (make-array LinkOption 0)))
                          :allowed-paths (vec (sort (or (:allowed-paths options) [])))
                          :provider (:provider options) :model-build-id (:model-build-id saved)}
                   (:effects options) (assoc :effects (effects/configure! (:effects options)))
                   (:context options) (assoc :context (context/configure! (:context options)))
                   (:coding options) (assoc :coding (coding/configure! (:workspace saved) (:coding options) (:coding saved))))
          runtime (worker/runtime! (.resolve (files/path root) "store/runtimes"))
          report {:kind :restored-launch-environment
                  :original-rg (get-in saved [:coding :rg]) :resolved-rg (get-in config [:coding :rg])
                  :config-matches? (= config saved)
                  :host-build-matches? (= (:host-build-id installation) (app/host-build-id (:model-build-id saved)))
                  :worker-runtime-matches? (= (:worker-runtime-id installation) (:id runtime))}]
      (files/write-new! (files/path output) (json/write-str (schema/json-value report)))
      (prn report)
      (assert (every? true? ((juxt :config-matches? :host-build-matches? :worker-runtime-matches?) report))))))
