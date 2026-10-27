(require '[ca.jhuo.harness.agent :as agent]
         '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.driver :as driver]
         '[ca.jhuo.harness.effect-fixture :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.manager :as manager]
         '[ca.jhuo.harness.schema :as schema]
         '[ca.jhuo.harness.session-effects-live :as live]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json])
(import '[java.nio.file Files CopyOption LinkOption])

(defn invoke! [host session input]
  (let [s (:store host)]
    (driver/run-turn! (manager/capture! host) agent/initial-state
                      {:event/type :operator/invoke :call {:tool live/tool-name :call/id session :arguments input}}
                      {:session-id session :mode :operator :limits live/limits
                       :record! #(store/record-event! s session %)
                       :events-since! (fn [n] (filterv #(> (:event/seq %) n) (store/events s session)))
                       :with-transaction! (fn [f] (store/transaction! s (fn [_] (f))))})))

(let [[original destination mode] *command-line-args*
      root (.toAbsolutePath (files/mkdirs! destination))
      input (.resolve root "input")
      _ (when (= mode "install-grade")
          (files/mkdirs! input)
          (doseq [name ["package.edn" "plugin.clj"]]
            (Files/copy (.resolve (files/path original) name) (.resolve input name) (make-array CopyOption 0))))
      record (files/decode (files/read-bounded (.resolve input "package.edn") 65536))
      source (files/read-bounded (.resolve input "plugin.clj") 262144)
      _ (assert (= (:source-sha256 record) (files/sha256 source)))
      host (fixture/open! root)
      result
      (try
        (let [before (count (store/records (:store host) :packages))
              candidate (when (= mode "install-grade")
                          (let [candidate (fixture/candidate! host "original-model-candidate" (:manifest record) source)]
                            (files/write-new! (.resolve root "candidate.edn") (files/encode candidate))
                            (when-not (= :accept (get-in candidate [:check :decision]))
                              (throw (ex-info "The unchanged model candidate was rejected before installation"
                                              {:error/type :requalification/rejected :check (:check candidate)})))
                            (let [installed (fixture/install! host "install-original" candidate)]
                              (files/write-new! (.resolve root "installation.edn") (files/encode installed))
                              (assert (= :completed (:status installed))))
                            candidate))
              cases (if (= mode "install-grade")
                      (into [{:id "original-task" :text " Zulu \nalpha\n\n BETA\nAlpha\n"
                              :labels ["alpha" "beta" "zulu"] :source "build-input.txt" :target "labels.txt"}]
                            live/holdouts)
                      [{:id "fresh-jvm-reuse" :text "Kiwi\nAPPLE\n kiwi \nλ\n\n"
                        :labels ["apple" "kiwi" "λ"] :source "reuse-input.txt" :target "labels.txt"}])
              checks
              (mapv (fn [{:keys [id text labels source target existing]}]
                      (let [input {:source (or source (str id "-input.txt")) :target (or target (str id "-output.txt"))}
                            workspace (.resolve root "workspace")
                            input-file (.resolve workspace (:source input))
                            output-file (.resolve workspace (:target input))
                            _ (files/write-new! input-file text)
                            _ (when existing (files/write-new! output-file existing))
                            actual (invoke! host id input)
                            facts (store/events (:store host) id)
                            check (live/workflow-check facts input labels
                                                       (when (Files/exists output-file (make-array LinkOption 0))
                                                         (slurp (str output-file))))]
                        (files/write-new! (.resolve root (str id "-events.edn")) (files/encode facts))
                        (assoc check :id id :passed? (and (:passed? check) (= :completed (:status actual))
                                                         (= text (slurp (str input-file))))))) cases)
              original? (every? #(= (files/sha256-file (.resolve (files/path original) %))
                                    (files/sha256-file (.resolve input %))) ["package.edn" "plugin.clj"])
              after (count (store/records (:store host) :packages))
              summary {:mode mode :source-sha256 (:source-sha256 record) :original-package-id (:package-id record)
                       :original-bytes-unchanged? original? :packages-before before :packages-after after
                       :candidate-check (:check candidate) :installation-revision (:revision (manager/capture! host))
                       :checks checks :passed (count (filter :passed? checks)) :total (count checks)
                       :new-glm-calls 0 :passed? (and original? (every? :passed? checks)
                                                    (if (= mode "reuse") (= 1 before after) (= 0 before)))}]
          (files/write-new! (.resolve root (str mode "-records.edn"))
                            (files/encode {:packages (store/records (:store host) :packages)
                                           :evaluations (store/records (:store host) :evaluations)}))
          summary)
        (finally (app/close! host)))]
  (files/write-new! (.resolve root (str mode ".edn")) (files/encode result))
  (files/write-new! (.resolve root (str mode ".json")) (json/write-str (schema/json-value result)))
  (prn (dissoc result :checks :candidate-check))
  (shutdown-agents)
  (System/exit (if (:passed? result) 0 2)))
