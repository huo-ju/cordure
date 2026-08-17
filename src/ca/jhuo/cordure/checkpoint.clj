(ns ca.jhuo.cordure.checkpoint
  "Named durability boundaries used by crash-matrix tests and embedders that
   need deterministic fault injection. The default hook is deliberately a
   no-op; workflow semantics must never depend on it.")

(def ^:dynamic *checkpoint-hook* nil)

(defn reached!
  "Reports that all writes preceding `point` are durable. A test hook may halt
   the JVM at this boundary; production execution simply returns `point`."
  ([point] (reached! point nil))
  ([point context]
   (when *checkpoint-hook*
     (*checkpoint-hook* point context))
   point))
