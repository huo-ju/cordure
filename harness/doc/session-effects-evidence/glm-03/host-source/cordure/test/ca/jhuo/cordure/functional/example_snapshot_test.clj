(ns ca.jhuo.cordure.functional.example-snapshot-test
  (:require [ca.jhuo.cordure :as cordure]
            [ca.jhuo.cordure.examples :as examples]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest beginner-examples-cover-minimal-and-shared-programs
  (is (= "Hello, Ada!"
         (examples/run-minimal-example {:name "Ada"})))
  (let [calls (atom 0)
        result
        (examples/run-shared-example
         (fn [_] (swap! calls inc))
         {:request :shared})]
    (is (= {:left [:left 1] :right [:right 1]} result))
    (is (= 1 @calls))))

(deftest custom-fold-example-covers-the-ordered-fold-input-contract
  (is (= {:items
          {:target :items
           :identities [[:plugin/a :first] [:plugin/b :second]]
           :values [:a :b]}}
         (examples/run-capture-fold-example))))

(deftest integrated-example-covers-version-switch-multi-entry-and-refold
  (let [{:keys [old-result new-result health-result snapshot]}
        (examples/run-example)]
    (is (= 1 (get-in old-result
                     [:application/repository
                      :repository/database
                      :database/version])))
    (is (= 2 (get-in new-result
                     [:application/repository
                      :repository/database
                      :database/version])))
    (is (= {:healthy? true :database/version 2} health-result))
    (is (= {"/" :home "/admin" :admin}
           (get-in snapshot [:root :routes])))
    (is (= [] (get-in snapshot [:root :empty])))))

(deftest runtime-example-covers-prepare-atomic-switch-and-code-pinning
  (let [{:keys [before-switch after-switch pinned-old root]}
        (examples/run-runtime-example)]
    (is (= 1 (get-in before-switch
                     [:application/repository
                      :repository/database
                      :database/version])))
    (is (= 2 (get-in after-switch
                     [:application/repository
                      :repository/database
                      :database/version])))
    (is (= 1 (get-in pinned-old
                     [:application/repository
                      :repository/database
                      :database/version])))
    (is (= {"/" :home "/admin" :admin} (:routes root)))
    (is (= [:start-a :start-b] (:hooks root)))))

(deftest trusted-current-snapshot-round-trips-and-remains-usable
  (let [snapshot (:snapshot (examples/run-example))
        restored (edn/read-string (pr-str snapshot))]
    (is (= snapshot restored))
    (is (= 2
           (get-in (cordure/run (:generation restored)
                                examples/handler-registry
                                :application
                                {:restored true})
                   [:application/repository
                    :repository/database
                    :database/version])))
    (is (= (:root restored)
           (cordure/refold examples/target-specs
                           examples/fold-registry
                           (:contributions restored))))))

(deftest functions-are-explicitly-outside-the-snapshot-contract
  (is (thrown? RuntimeException
               (edn/read-string (pr-str {:not-snapshot-data identity})))))

(def supported-edn-gen
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/vector inner 0 5)
                  (gen/map gen/keyword inner {:max-elements 5})
                  (gen/set inner {:max-elements 5})]))
   (gen/one-of [gen/int gen/boolean gen/string-alphanumeric gen/keyword
                (gen/return nil)])))

(defspec supported-edn-snapshot-values-round-trip 100
  (prop/for-all [contribution-value supported-edn-gen
                 root-value supported-edn-gen]
    (let [generation
          (cordure/compile-program
           {:components {:entry {:handler :entry}}
            :entries #{:entry}})
          snapshot {:generation generation
                    :contributions
                    {:owner {:id {:target :target
                                  :value contribution-value}}}
                    :root {:target root-value}}]
      (= snapshot (edn/read-string (pr-str snapshot))))))
