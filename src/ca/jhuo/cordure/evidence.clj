(ns ca.jhuo.cordure.evidence
  "Closed durable evidence produced at host/Adapter exception boundaries.")

(defn exception-evidence
  "Projects an arbitrary host Throwable into a constant-only durable schema.

   Deliberately does not call getMessage, ex-data, printing, hashing or any
   method implemented by the Throwable. Boundary-specific detail belongs in
   the trusted context supplied by Cordure, never in attacker-controlled
   exception data."
  [context]
  {:error/type :adapter/exception
   :context context
   :message "Host boundary raised an exception"})
