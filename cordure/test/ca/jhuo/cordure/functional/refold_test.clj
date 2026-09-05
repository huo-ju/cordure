(ns ca.jhuo.cordure.functional.refold-test
  (:require [ca.jhuo.cordure :as cordure]
            [ca.jhuo.cordure.functional.refold :as refold]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def target-specs
  {:routes {:fold :unique-map}
   :hooks {:fold :ordered-vector}
   :empty {:fold :ordered-vector}})

(def fold-registry
  {:unique-map refold/unique-map
   :ordered-vector refold/ordered-vector})

(def contributions
  {:plugin/b {:route/admin {:target :routes
                            :value {:key "/admin" :value :admin}}
              :hook/start {:target :hooks :value :start-b}}
   :plugin/a {:route/home {:target :routes
                           :value {:key "/" :value :home}}
              :hook/start {:target :hooks :value :start-a}}})

(defn- error-data [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo exception
      (ex-data exception))))

(deftest rebuilds-multiple-targets-with-stable-owner-identity-order
  (let [root (refold/refold target-specs fold-registry contributions)]
    (is (= {:routes {"/" :home "/admin" :admin}
            :hooks [:start-a :start-b]
            :empty []}
           root))
    (is (= root
           (refold/refold target-specs fold-registry
                          (into (array-map) (reverse contributions)))))))

(deftest target-folds-receive-only-their-records
  (let [observed
        (refold/refold
         {:a {:fold :capture} :b {:fold :capture}}
         {:capture identity}
         {:owner {:one {:target :a :value 1}
                  :two {:target :b :value 2}}})]
    (is (= :a (get-in observed [:a :target])))
    (is (= [1] (mapv :value (get-in observed [:a :contributions]))))
    (is (= :b (get-in observed [:b :target])))
    (is (= [2] (mapv :value (get-in observed [:b :contributions]))))))

(deftest owner-removal-is-an-exact-full-rebuild
  (let [remaining (dissoc contributions :plugin/a)
        expected {:routes {"/admin" :admin}
                  :hooks [:start-b]
                  :empty []}]
    (is (= expected (refold/refold target-specs fold-registry remaining)))
    (is (= (refold/refold target-specs fold-registry contributions)
           (refold/refold target-specs fold-registry
                          (dissoc contributions :owner-that-does-not-exist))))))

(deftest keyword-and-string-identities-have-an-explicit-total-order
  (let [root
        (refold/refold
         {:items {:fold :ordered-vector}}
         fold-registry
         {"string-owner" {"string-id" {:target :items :value :string}}
          :keyword-owner {:keyword-id {:target :items :value :keyword}}})]
    (is (= [:keyword :string] (:items root)))))

(deftest refold-error-matrix
  (testing "unknown target"
    (let [data (error-data
                #(refold/refold target-specs fold-registry
                                {:owner {:id {:target :unknown :value 1}}}))]
      (is (= :refold/target-missing (:error/type data)))
      (is (= {:target :unknown :owner :owner :contribution/id :id}
             (select-keys data [:target :owner :contribution/id])))))
  (testing "missing and non-callable fold"
    (is (= {:error/type :refold/handler-missing
            :target :x
            :fold :missing}
           (error-data #(refold/refold {:x {:fold :missing}} {} {}))))
    (is (= {:error/type :refold/handler-not-callable
            :target :x
            :fold :bad}
           (error-data #(refold/refold {:x {:fold :bad}} {:bad 1} {}))))
    (is (= {:error/type :refold/handler-not-pinned
            :target :x
            :fold :direct-var}
           (error-data
            #(cordure/refold {:x {:fold :direct-var}}
                             {:direct-var #'clojure.core/identity}
                             {})))))
  (testing "built-in conflict is a real failure branch"
    (let [data (error-data
                #(refold/refold
                  {:x {:fold :unique-map}}
                  fold-registry
                  {:a {:one {:target :x :value {:key :same :value 1}}}
                   :b {:two {:target :x :value {:key :same :value 2}}}}))]
      (is (= :fold/conflict (:error/type data)))
      (is (= :same (:key data))))))

(deftest refold-validation-order-is-independent-of-map-construction-order
  (let [invalid-targets-a (array-map :z {} :a {})
        invalid-targets-b (array-map :a {} :z {})
        target-error-a (error-data #(refold/refold invalid-targets-a {} {}))
        target-error-b (error-data #(refold/refold invalid-targets-b {} {}))
        invalid-contributions-a
        (array-map :z-owner {:id {:target "invalid" :value 1}}
                   :a-owner {:id {:target "invalid" :value 2}})
        invalid-contributions-b
        (array-map :a-owner {:id {:target "invalid" :value 2}}
                   :z-owner {:id {:target "invalid" :value 1}})
        contribution-error-a
        (error-data #(refold/refold {:known {:fold :known}}
                                    {:known identity}
                                    invalid-contributions-a))
        contribution-error-b
        (error-data #(refold/refold {:known {:fold :known}}
                                    {:known identity}
                                    invalid-contributions-b))]
    (is (= target-error-a target-error-b))
    (is (= [:targets :a] (:path target-error-a)))
    (is (= contribution-error-a contribution-error-b))
    (is (= [:contributions :a-owner :id :target]
           (:path contribution-error-a)))
    (is (not (contains? contribution-error-a :value)))))

(deftest refold-invalid-errors-never-retain-host-values
  (doseq [[target-specs contributions expected-path expected-reason]
          [[{(Object.) {:fold :x}} {} [:targets]
            :targets-must-be-keywords]
           [{:x {:fold :x}} {(Object.) {}} [:contributions]
            :owner-ids-must-be-keywords-or-strings]
           [{:x {:fold :x}}
            {:owner {:id {:target (Object.) :value :ignored}}}
            [:contributions :owner :id :target]
            :target-must-be-keyword]]]
    (let [data (error-data #(refold/refold target-specs {:x identity}
                                                 contributions))]
      (is (= {:error/type :refold/invalid
              :path expected-path
              :reason expected-reason}
             data))
      (is (= data (read-string (pr-str data)))))))

(deftest fold-exceptions-propagate-unchanged
  (let [cause (ex-info "fold failed" {:from :fold})]
    (try
      (refold/refold {:x {:fold :x}}
                     {:x (fn [_] (throw cause))}
                     {})
      (is false "expected fold exception")
      (catch Throwable actual
        (is (identical? cause actual))))))

(def contributions-gen
  (gen/fmap
   (fn [owners]
     (into {}
           (keep-indexed
            (fn [owner-index values]
              (when (seq values)
                [(keyword (str "owner-" owner-index))
                 (into {}
                       (map-indexed
                        (fn [contribution-index value]
                          [(keyword (str "contribution-" contribution-index))
                           {:target :items :value value}])
                        values))]))
            owners)))
   (gen/vector (gen/vector gen/int 0 6) 0 8)))

(defspec owner-removal-equals-building-directly-from-remaining-input 100
  (prop/for-all [all contributions-gen
                 owner-index gen/nat]
    (let [owners (vec (keys all))
          owner (when (seq owners) (nth owners (mod owner-index (count owners))))
          remaining (dissoc all owner)
          expected
          (->> remaining
               (mapcat (fn [[owner owned]]
                         (map (fn [[id contribution]]
                                {:owner owner
                                 :id id
                                 :value (:value contribution)})
                              owned)))
               (sort-by (fn [{:keys [owner id]}]
                          [(name owner) (name id)]))
               (mapv :value))]
      (= {:items expected}
         (refold/refold {:items {:fold :ordered-vector}}
                        fold-registry
                        remaining)))))
