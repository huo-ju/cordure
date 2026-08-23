(ns kernel-round-4-ks21-gate
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema-4-test :as ks21-test]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :as test]))

(def approved-baseline
  "456a777f1d745a48ab28e9d59d525c0154bbf37b")

(def approval-file "doc/evidence/kernel-round-4-ks21-approval.edn")
(def characterization-file "doc/evidence/kernel-round-4-ks21-a.edn")

(defn- run-test-vars [vars]
  (binding [test/*report-counters* (ref test/*initial-report-counters*)]
    (test/test-vars vars)
    @test/*report-counters*))

(let [approval (edn/read-string (slurp (io/file approval-file)))
      boundary (edn/read-string
                (slurp "doc/evidence/kernel-round-4-boundary-baseline.edn"))
      fixture (ks21-test/corpus)
      result (run-test-vars
              [#'ks21-test/ks21-a-schema-3-corpus-is-content-addressed
               #'ks21-test/ks21-a-schema-3-full-anchored-and-compacted-replay
               #'ks21-test/ks21-a-schema-4-is-still-red-before-implementation])
      semantic
      {:evidence/type :kernel-round-4-ks21-a
       :approval/id (:approval/id approval)
       :baseline/commit approved-baseline
       :stage :KS21-A
       :production-semantics/change :none
       :fixture/id (:fixture/id fixture)
       :fixture/source-hashes
       (select-keys (:expected fixture)
                    [:checkpoint/hash :journal/full-sha256
                     :journal/compacted-sha256])
       :inventory
       {:checkpoint/write kernel/checkpoint-schema-version
        :checkpoint/read #{kernel/checkpoint-schema-version}
        :state-slots (count (kernel/initial-state))
        :journal/format journal/journal-format-version
        :commands (count (get-in boundary [:commands :routed]))
        :events (count kernel/event-types)}
       :red-cases #{:schema-4 :schema-2 :future-schema :ks19-shape}
       :validation {:targeted {:tests (:test result)
                               :assertions (:pass result)
                               :failures (:fail result)
                               :errors (:error result)}}}
      report (canonical/with-content-id :kernel-round-4-ks21-a :evidence/id
                                        semantic)]
  (canonical/assert-content-id! :kernel-round-4-ks21-approval :approval/id
                                approval)
  (canonical/assert-content-id! :kernel-schema-3-fixture :fixture/id fixture)
  (when-not (= approved-baseline (:execution-baseline/commit approval))
    (throw (ex-info "KS21 approval baseline differs from the fixed Gate baseline"
                    {:error/type :ks21/baseline-drift})))
  (when-not (and (zero? (:fail result)) (zero? (:error result)))
    (throw (ex-info "KS21-A characterization failed"
                    {:error/type :ks21/characterization-failed
                     :result result})))
  (when (.isFile (io/file characterization-file))
    (let [checked-in (edn/read-string (slurp characterization-file))]
      (canonical/assert-content-id! :kernel-round-4-ks21-a :evidence/id
                                    checked-in)
      (when-not (= report checked-in)
        (throw (ex-info "KS21-A evidence differs from derived Gate result"
                        {:error/type :ks21/evidence-drift
                         :expected (:evidence/id report)
                         :actual (:evidence/id checked-in)})))))
  (prn report))

(shutdown-agents)
