(ns ca.jhuo.cordure.module-seam
  "Domain-neutral KS22 seam. Durable paths receive only a validated runtime
   context and resolve exact installed specs through its InertHost."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.module-runtime :as module-runtime]))

(def install-command-keys
  #{:command/type :module/ref :module/instance-key :catalog/id
    :catalog-runtime/id :generation/id :activation/id :grant/id :fence})
(def route-command-keys
  #{:command/type :module/instance-id :module/command})
(def upgrade-command-keys
  #{:command/type :module/instance-id :module/ref :module/instance-key
    :catalog/id :catalog-runtime/id :generation/id :activation/id :grant/id
    :fence})
(def retire-command-keys
  #{:command/type :module/instance-id :reason})

(def authority-view-keys
  #{:module/instance-id :catalog/id :generation/id :activation/id
    :grant/id :fence :module/status})

(defn- fail [message data]
  (throw (ex-info message data)))

(defn- exact-map! [value expected error-type]
  (when-not (and (map? value) (= expected (set (keys value))))
    (fail "Value is outside the exact generic Module seam grammar"
          {:error/type error-type :expected/keys expected
           :actual/keys (when (map? value) (set (keys value)))}))
  (canonical/assert-strict-edn! value :module-seam)
  value)

(defn- host! [runtime-context]
  (checkpoint-schema/assert-runtime-context! runtime-context)
  (or (:module-host runtime-context)
      (fail "Module command requires an installed Host"
            {:error/type :module/runtime-required})))

(defn- require-record [state instance-id]
  (or (get-in state [:kernel/modules instance-id])
      (fail "Module instance does not exist"
            {:error/type :module/instance-missing
             :module/instance-id instance-id})))

(defn- assert-pin-authority!
  [state pin module-ref]
  (let [catalog-id (:catalog/id pin)
        runtime-id (:catalog-runtime/id pin)
        generation-id (:generation/id pin)
        activation-id (:activation/id pin)
        grant-id (:grant/id pin)
        fence (:fence pin)
        catalog (or (get-in state [:trusted-catalogs catalog-id])
                    (fail "Module Catalog is not trusted"
                          {:error/type :module/catalog-untrusted
                           :catalog/id catalog-id}))
        generation (or (get-in state [:generations generation-id])
                       (fail "Module Generation is missing"
                             {:error/type :module/generation-missing
                              :generation/id generation-id}))
        activation (or (get-in state [:activations activation-id])
                       (fail "Module Activation is missing"
                             {:error/type :module/activation-missing
                              :activation/id activation-id}))
        grant (or (get-in state [:grants grant-id])
                  (fail "Module Grant is missing"
                        {:error/type :module/grant-missing :grant/id grant-id}))
        build (get-in state [:builds (:build/id generation)])
        installed-runtime-id (get-in build [:catalog-runtime :catalog-runtime/id])
        catalog-specs (or (:module-specs catalog) [])]
    (when-not (and (= catalog-id (:catalog/id generation) (:catalog/id grant))
                   (= generation-id (:generation/id activation)
                      (:generation/id grant))
                   (= activation-id (:activation/id grant))
                   (= fence (:fence generation) (:fence grant))
                   (= runtime-id installed-runtime-id)
                   (= :active (:generation/status generation))
                   (= :active (:status activation) (:status grant))
                   (some #(= module-ref
                             (select-keys % module-runtime/module-ref-keys))
                         catalog-specs))
      (fail "Core authority does not admit the pinned Module instance"
            {:error/type :module/authority-invalid
             :module/ref module-ref
             :pin (select-keys pin
                               [:catalog/id :catalog-runtime/id :generation/id
                                :activation/id :grant/id :fence])})))
  pin)

(defn authority-view
  [state record]
  (module-runtime/assert-module-record! record)
  (let [view (select-keys record authority-view-keys)]
    (assert-pin-authority! state record (module-runtime/module-ref record))
    (when-not (= authority-view-keys (set (keys view)))
      (fail "Module authority view is incomplete"
            {:error/type :module/authority-view}))
    view))

(defn- install-record
  [runtime-context state command]
  (let [host (host! runtime-context)
        ref (:module/ref command)
        _ (exact-map! ref module-runtime/module-ref-keys :module/ref-grammar)
        initial-state (module-runtime/installed-initial-state host ref)
        _ (assert-pin-authority! state command ref)
        preimage (merge (select-keys command module-runtime/instance-preimage-keys)
                        {:module/spec-id (:module/spec-id ref)})
        instance-id (module-runtime/module-instance-id preimage)
        record (merge preimage ref
                      {:module/instance-id instance-id
                       :grant/id (:grant/id command)
                       :fence (:fence command)
                       :module/status :active
                       :module/state initial-state})]
    (when (contains? (:kernel/modules state) instance-id)
      (fail "Module instance identity is immutable"
            {:error/type :module/instance-duplicate
             :module/instance-id instance-id}))
    (module-runtime/assert-installed-record! host record)))

(defn decide
  [runtime-context state command]
  (let [command-type (:command/type command)
        host (host! runtime-context)]
    (case command-type
      :module/install
      (let [_ (exact-map! command install-command-keys
                          :module/install-command-grammar)
            record (install-record runtime-context state command)]
        {:events [{:event/type :module/installed :module/record record}]
         :reply {:module/instance-id (:module/instance-id record)
                 :module/status :active}})

      :module/command
      (let [_ (exact-map! command route-command-keys
                          :module/route-command-grammar)
            record (require-record state (:module/instance-id command))
            _ (when-not (= :active (:module/status record))
                (fail "Retired Module cannot receive commands"
                      {:error/type :module/instance-retired
                       :module/instance-id (:module/instance-id record)}))
            _ (module-runtime/assert-installed-record! host record)
            decision (module-runtime/decide-installed
                      host (module-runtime/module-ref record)
                      (:module/state record) (authority-view state record)
                      (:module/command command))]
        (when (seq (:kernel/requests decision))
          (fail "Kernel requests require KS22 authority mediation"
                {:error/type :module/capability-mediation-required}))
        {:events (mapv (fn [module-event]
                         {:event/type :module/emitted
                          :module/instance-id (:module/instance-id record)
                          :module/event module-event})
                       (:module/events decision))
         :reply (:reply decision)})

      :module/upgrade
      (let [_ (exact-map! command upgrade-command-keys
                          :module/upgrade-command-grammar)
            old-record (require-record state (:module/instance-id command))
            _ (when-not (= :active (:module/status old-record))
                (fail "Only an active Module can upgrade"
                      {:error/type :module/instance-retired}))
            target-record (install-record runtime-context state command)
            migrated-state (module-runtime/migrate-installed
                            host (module-runtime/module-ref old-record)
                            (module-runtime/module-ref target-record)
                            (:module/state old-record))
            target-record (assoc target-record :module/state migrated-state)]
        {:events [{:event/type :module/upgraded
                   :module/instance-id (:module/instance-id old-record)
                   :module/record target-record}]
         :reply {:module/instance-id (:module/instance-id target-record)
                 :previous/module-instance-id
                 (:module/instance-id old-record)
                 :module/status :active}})

      :module/retire
      (let [_ (exact-map! command retire-command-keys
                          :module/retire-command-grammar)
            record (require-record state (:module/instance-id command))]
        (when-not (= :active (:module/status record))
          (fail "Module is already retired"
                {:error/type :module/instance-retired}))
        {:events [{:event/type :module/retired
                   :module/instance-id (:module/instance-id record)
                   :reason (:reason command)}]
         :reply {:module/instance-id (:module/instance-id record)
                 :module/status :retired}})

      (fail "Unknown generic Module command"
            {:error/type :module/command-type :command/type command-type}))))

(defn evolve
  [runtime-context state event]
  (let [host (host! runtime-context)]
    (case (:event/type event)
      :module/installed
      (let [record (:module/record event)]
        (module-runtime/assert-installed-record! host record)
        (assoc-in state [:kernel/modules (:module/instance-id record)] record))

      :module/emitted
      (let [instance-id (:module/instance-id event)
            record (require-record state instance-id)
            local-state (module-runtime/evolve-installed
                         host (module-runtime/module-ref record)
                         (:module/state record) (:module/event event))]
        (assoc-in state [:kernel/modules instance-id :module/state] local-state))

      :module/upgraded
      (let [old-id (:module/instance-id event)
            new-record (:module/record event)
            old-record (require-record state old-id)]
        (module-runtime/assert-installed-record! host new-record)
        (-> state
            (assoc-in [:kernel/modules old-id :module/status] :retired)
            (assoc-in [:kernel/modules (:module/instance-id new-record)]
                      new-record)))

      :module/retired
      (let [instance-id (:module/instance-id event)]
        (require-record state instance-id)
        (assoc-in state [:kernel/modules instance-id :module/status] :retired))

      (fail "Unknown generic Module event"
            {:error/type :module/event-type :event/type (:event/type event)}))))
