(ns ca.jhuo.cordure.modules.ks23
  "Explicit KS23 implementation bundle. Catalog descriptors remain data; this
   injected bundle is the only place that joins them to trusted Vars."
  (:require [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.modules.deadline-quota :as deadline-quota]
            [ca.jhuo.cordure.modules.scheduler :as scheduler]))

(def specs
  [scheduler/spec-v1 scheduler/spec-v2 deadline-quota/spec-v1])

(def registry
  (module-runtime/host-registry
   {:handlers (vec (concat scheduler/handler-vars
                           deadline-quota/handler-vars))
    :schemas (merge scheduler/schema-vars deadline-quota/schema-vars)}))

(def host (module-runtime/inert-host registry specs))

(defn runtime-context []
  (checkpoint-schema/runtime-context
   host specs #{:kernel/intent-request :kernel/borrower-request}))
