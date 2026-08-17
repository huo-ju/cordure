(ns ca.jhuo.cordure.secret
  "Opaque Secret operations for Programs/Candidates and an explicitly trusted
   host-only escape hatch for Adapter implementations. A host callback can
   derive or exfiltrate plaintext; the API does not claim otherwise."
  (:require [ca.jhuo.cordure.canonical :as canonical]))

(defprotocol TrustedHostSecretResolver
  (with-secret-trusted-host!
    [resolver secret-reference trusted-adapter-id f]
    "Provides plaintext only to trusted host Adapter code. This boundary can
     audit access but cannot prevent derived leakage by the callback."))

(defprotocol OpaqueSecretBroker
  (issue-opaque-reference! [resolver secret-reference purpose])
  (perform-secret-operation! [resolver opaque-reference operation payload]))

(defn- bytes->hex [bytes]
  (apply str (map #(format "%02x" (bit-and (int %) 0xff)) bytes)))

(defrecord MemorySecretResolver [secrets allowed-scopes audit opaque-references]
  TrustedHostSecretResolver
  (with-secret-trusted-host! [_ secret-reference trusted-adapter-id f]
    (canonical/assert-edn! secret-reference :secret-reference)
    (when-not (qualified-keyword? trusted-adapter-id)
      (throw (ex-info "Trusted Secret access requires an attributed Adapter"
                      {:error/type :secret/trusted-adapter-attribution})))
    (when-not (ifn? f)
      (throw (ex-info "Trusted Secret host callback is not callable"
                      {:error/type :secret/trusted-host-callback})))
    (let [reference (:secret/ref secret-reference)
          secret (get @secrets reference ::missing)]
      (when (and allowed-scopes
                 (not (contains? allowed-scopes (:required-scope secret-reference))))
        (throw (ex-info "Secret scope is not authorized"
                        {:error/type :secret/scope
                         :required-scope (:required-scope secret-reference)})))
      (when (= secret ::missing)
        (throw (ex-info "Secret reference is unavailable"
                        {:error/type :secret/not-found :secret/ref reference})))
      (swap! audit conj {:secret/ref reference
                         :required-scope (:required-scope secret-reference)
                         :trusted-adapter/id trusted-adapter-id
                         :action :trusted-host-plaintext-access})
      (f secret)))
  OpaqueSecretBroker
  (issue-opaque-reference! [_ secret-reference purpose]
    (canonical/assert-edn! secret-reference :secret-reference)
    (when (and allowed-scopes
               (not (contains? allowed-scopes (:required-scope secret-reference))))
      (throw (ex-info "Secret scope is not authorized"
                      {:error/type :secret/scope})))
    (when-not (contains? @secrets (:secret/ref secret-reference))
      (throw (ex-info "Secret reference is unavailable"
                      {:error/type :secret/not-found})))
    (let [semantic {:secret/ref (:secret/ref secret-reference)
                    :required-scope (:required-scope secret-reference)
                    :purpose purpose}
          opaque-ref (canonical/content-id :opaque-secret semantic)]
      (swap! opaque-references assoc opaque-ref semantic)
      (swap! audit conj {:secret/ref (:secret/ref secret-reference)
                         :required-scope (:required-scope secret-reference)
                         :purpose purpose :action :opaque-reference-issued})
      {:opaque/ref opaque-ref :purpose purpose}))
  (perform-secret-operation! [_ opaque-reference operation payload]
    (canonical/assert-edn! opaque-reference :opaque-secret-reference)
    (canonical/assert-edn! payload :secret-operation-payload)
    (let [semantic (get @opaque-references (:opaque/ref opaque-reference))
          secret (get @secrets (:secret/ref semantic))]
      (when-not semantic
        (throw (ex-info "Opaque Secret reference is unknown"
                        {:error/type :secret/opaque-reference})))
      (swap! audit conj {:secret/ref (:secret/ref semantic)
                         :purpose (:purpose semantic) :operation operation})
      (case operation
        :hmac-sha256
        (let [mac (javax.crypto.Mac/getInstance "HmacSHA256")
              key (javax.crypto.spec.SecretKeySpec.
                   (.getBytes ^String secret "UTF-8") "HmacSHA256")]
          (.init mac key)
          {:digest (bytes->hex
                    (.doFinal mac (.getBytes ^String (:message payload) "UTF-8")))})

        :present? {:present? true}

        (throw (ex-info "Secret operation is not allow-listed"
                        {:error/type :secret/operation :operation operation}))))))

(defn memory-secret-resolver
  ([secrets] (memory-secret-resolver secrets nil))
  ([secrets allowed-scopes]
   (->MemorySecretResolver (atom secrets) allowed-scopes (atom []) (atom {}))))

(defn secret-audit [resolver] @(:audit resolver))
