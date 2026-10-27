(require '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.store :as store]
         '[clojure.java.io :as io])
(import '[java.sql DriverManager])
(Class/forName "org.sqlite.JDBC")
(let [[original output] *command-line-args*
      directory (io/file original)
      record (files/decode (slurp (io/file directory "package.edn")))
      source (slurp (io/file directory "plugin.clj"))
      database (io/file (.getParentFile (.getParentFile directory)) "harness.sqlite")]
  (with-open [db (DriverManager/getConnection (str "jdbc:sqlite:file:" (.getAbsolutePath database) "?mode=ro"))]
    (let [s {:db db :mutex (Object.)}
          facts (store/events s "build")
          request (first (filter #(and (= :tool/requested (:event/type %))
                                       (= (:created-command record) (get-in % [:command :command/id]))) facts))
          command (:command request)
          models (filter #(and (= :model/result (:event/type %))
                               (some (fn [call] (= (:call/id command) (:call/id call)))
                                     (get-in % [:response :calls]))) facts)
          proposed (filter #(= (:call/id command) (:call/id %))
                           (mapcat #(get-in % [:response :calls]) models))
          exact? (and (= 1 (count proposed)) (= 1 (count models))
                      (= "plugin_manager" (:tool command))
                      (= "save_package" (get-in command [:arguments :action]))
                      (= (select-keys command [:tool :call/id :arguments]) (first proposed))
                      (= source (get-in command [:arguments :source]))
                      (= (:source-sha256 record) (files/sha256 source))
                      (= (schema/json-value (:manifest record))
                         (schema/json-value (get-in command [:arguments :manifest]))))]
      (assert exact? "Candidate does not exactly match its recorded model submission")
      (files/write-new! (files/path output)
                        (files/encode {:exact-model-submission? true :package-id (:package-id record)
                                       :source-sha256 (:source-sha256 record)
                                       :model-result (first models) :save-request request}))
      (prn {:exact-model-submission? true :package-id (:package-id record)}))))
