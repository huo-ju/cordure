(ns ca.jhuo.cordure.order-demo
  "A runnable learning demo for provider replacement, bundle switching, and replay."
  (:require [ca.jhuo.cordure :as cordure]
            [ca.jhuo.cordure.functional.refold :as folds]
            [clojure.edn :as edn]
            [clojure.pprint :as pprint]))

(def regular-catalog
  {:coffee {:name "Coffee" :unit-price 100}
   :tea {:name "Tea" :unit-price 60}})

(def promotion-catalog
  {:coffee {:name "Coffee" :unit-price 80}
   :tea {:name "Tea" :unit-price 50}})

(defn catalog-handler [catalog version]
  (fn [{:keys [input]}]
    (let [sku (:sku input)]
      (if-let [product (get catalog sku)]
        (assoc product :sku sku :catalog/version version)
        (throw (ex-info "Unknown SKU"
                        {:error/type :demo/unknown-sku :sku sku}))))))

(defn pricing-v1 [{:keys [dependencies input]}]
  (let [product (:catalog dependencies)
        quantity (:quantity input)
        subtotal (* (:unit-price product) quantity)]
    {:sku (:sku product)
     :product (:name product)
     :catalog/version (:catalog/version product)
     :quantity quantity
     :subtotal subtotal
     :discount 0
     :total subtotal}))

(defn pricing-v2 [{:keys [dependencies input]}]
  (let [product (:catalog dependencies)
        quantity (:quantity input)
        subtotal (* (:unit-price product) quantity)
        discount-percent (if (= :vip (:customer/tier input)) 10 0)
        discount (quot (* subtotal discount-percent) 100)]
    {:sku (:sku product)
     :product (:name product)
     :catalog/version (:catalog/version product)
     :quantity quantity
     :subtotal subtotal
     :discount discount
     :total (- subtotal discount)}))

(defn checkout-handler [{:keys [dependencies input]}]
  {:order/id (:order/id input)
   :status :quoted
   :quote (:quote dependencies)})

(def base-program
  {:components
   {:catalog/regular
    {:handler :demo/catalog-regular :provides #{:catalog}}
    :catalog/promotion
    {:handler :demo/catalog-promotion :provides #{:catalog}}
    :pricing
    {:handler :demo/pricing
     :requires {:catalog :catalog}
     :provides #{:quote}}
    :checkout
    {:handler :demo/checkout
     :requires {:quote :quote}}}
   ;; Two components provide :catalog, so the consumer must select one explicitly.
   :wiring {[:pricing :catalog] :catalog/regular}
   :entries #{:checkout}})

(def promotion-program
  (assoc-in base-program [:wiring [:pricing :catalog]] :catalog/promotion))

(def base-handler-registry
  {:demo/catalog-regular (catalog-handler regular-catalog :regular-v1)
   :demo/catalog-promotion (catalog-handler promotion-catalog :promotion-v1)
   :demo/checkout checkout-handler})

(def target-specs
  {:routes {:fold :fold/unique-map}
   :payment-methods {:fold :fold/ordered-vector}})

(def fold-registry
  {:fold/unique-map folds/unique-map
   :fold/ordered-vector folds/ordered-vector})

(def contributions
  {:plugin/core
   {:checkout-route
    {:target :routes
     :value {:key "/checkout" :value :checkout/page}}
    :card
    {:target :payment-methods :value :card}}
   :plugin/paypal
   {:paypal-route
    {:target :routes
     :value {:key "/pay/paypal" :value :paypal/page}}
    :paypal
    {:target :payment-methods :value :paypal}}})

(defn prepare-bundle [program pricing-handler current-contributions]
  (cordure/prepare-runtime
   {:program program
    :handler-registry (assoc base-handler-registry
                             :demo/pricing pricing-handler)
    :target-specs target-specs
    :fold-registry fold-registry
    :contributions current-contributions}))

(def regular-bundle
  (prepare-bundle base-program pricing-v1 contributions))

(def promotion-bundle
  (prepare-bundle promotion-program pricing-v1 contributions))

(def vip-bundle
  (prepare-bundle promotion-program pricing-v2 contributions))

(def sample-order
  {:order/id "order-1001"
   :sku :coffee
   :quantity 2
   :customer/tier :vip})

(def recorded-orders
  [sample-order
   {:order/id "order-1002"
    :sku :tea
    :quantity 3
    :customer/tier :regular}])

(defn run-orders [bundle orders]
  (mapv #(cordure/run-runtime bundle :checkout %) orders))

(defn run-component-replacement-demo []
  (let [regular-generation (:generation regular-bundle)
        promotion-generation (:generation promotion-bundle)]
    {:regular-provider
     (get-in regular-generation [:bindings [:pricing :catalog]])
     :promotion-provider
     (get-in promotion-generation [:bindings [:pricing :catalog]])
     :execution-plan
     (get-in promotion-generation [:execution-plans :checkout])
     :before
     (cordure/run-runtime regular-bundle :checkout sample-order)
     :after-provider-replacement
     (cordure/run-runtime promotion-bundle :checkout sample-order)}))

(defn run-bundle-switch-demo []
  (let [current-runtime (atom promotion-bundle)
        before (cordure/run-runtime @current-runtime :checkout sample-order)
        pinned-old @current-runtime
        _ (reset! current-runtime vip-bundle)
        after (cordure/run-runtime @current-runtime :checkout sample-order)]
    {:before-code-switch before
     :after-code-switch after
     :old-bundle-still-runs
     (cordure/run-runtime pinned-old :checkout sample-order)}))

(defn run-refold-demo []
  (let [remaining (dissoc contributions :plugin/paypal)]
    {:all-plugins
     (cordure/refold target-specs fold-registry contributions)
     :after-paypal-removal
     (cordure/refold target-specs fold-registry remaining)}))

(defn run-replay-demo []
  (let [first-replay (run-orders regular-bundle recorded-orders)
        second-replay (run-orders regular-bundle recorded-orders)
        new-version-replay (run-orders vip-bundle recorded-orders)
        snapshot {:generation (:generation regular-bundle)
                  :contributions (:contributions regular-bundle)
                  :root (:root regular-bundle)}
        restored-snapshot (edn/read-string (pr-str snapshot))
        restored-results
        (mapv #(cordure/run (:generation restored-snapshot)
                            (:handler-registry regular-bundle)
                            :checkout
                            %)
              recorded-orders)]
    {:recorded-inputs recorded-orders
     :same-bundle-replay-equal? (= first-replay second-replay)
     :old-version-results first-replay
     :new-version-results new-version-replay
     :snapshot-round-trip? (= snapshot restored-snapshot)
     :restored-generation-replay-equal? (= first-replay restored-results)}))

(defn run-all []
  {:component-replacement (run-component-replacement-demo)
   :bundle-switch (run-bundle-switch-demo)
   :refold (run-refold-demo)
   :replay (run-replay-demo)})

(defn -main [& _args]
  (println "Cordure order demo")
  (pprint/pprint (run-all)))
