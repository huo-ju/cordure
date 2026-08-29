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
(def signal-command-keys
  #{:command/type :module/instance-id :signal/type :signal/subject
    :signal/payload :module/trusted-boundary?})
(def signal-subject-keys
  #{:generation/id :activation/id :fence})
(def installed-event-keys #{:event/type :module/record})
(def emitted-event-keys
  #{:event/type :module/instance-id :module/event})
(def upgraded-transfer-event-keys
  #{:event/type :module/instance-id :module/record :module/transfer-manifest})
(def retired-event-keys
  #{:event/type :module/instance-id :reason})
(def borrower-event-keys
  #{:event/type :module/instance-id :lease-ids :root-ids})
(def notification-failed-event-keys
  #{:event/type :module/instance-id :notification/type :subject/id
    :error/type})
(def progress-timeout-event-keys
  #{:event/type :kind :id :now :deadline :timeout-policy :reason})
(def obligation-keys
  #{:obligation/id :status :work/remaining :deadline :timeout-policy})

(def authority-view-keys
  #{:module/instance-id :catalog/id :generation/id :activation/id
    :grant/id :fence :module/status})

(def platform-request-types
  #{:kernel/intent-request :kernel/borrower-request})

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
  (or (get-in state [:kernel/modules :records instance-id])
      (fail "Module instance does not exist"
            {:error/type :module/instance-missing
             :module/instance-id instance-id})))

(defn- active-instance-ids [runtime-context state]
  (checkpoint-schema/assert-runtime-context! runtime-context)
  (let [instance-ids (get-in state [:kernel/modules :active-ids])]
    (when-not (set? instance-ids)
      (fail "Active Module identity index is invalid"
            {:error/type :module/active-index}))
    (vec (sort-by pr-str instance-ids))))

(defn- pending-child-intents [state instance-id]
  (seq (for [[intent-id intent] (:intents state)
             :when (and (= [:module instance-id]
                           (:parent-borrower/id intent))
                        (contains? #{:pending :dispatched :manual-reconciliation}
                                   (:status intent)))]
         intent-id)))

(defn- assert-pin-authority!
  ([state pin module-ref]
   (assert-pin-authority! state pin module-ref true))
  ([state pin module-ref require-active?]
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
        catalog-specs (:module-specs catalog)]
    (when-not (and (= catalog-id (:catalog/id generation) (:catalog/id grant))
                   (= generation-id (:generation/id activation)
                      (:generation/id grant))
                   (= activation-id (:activation/id grant))
                   (or (not require-active?)
                       (= fence (:fence generation) (:fence grant)))
                   (= runtime-id installed-runtime-id)
                   (or (not require-active?)
                       (and (= :active (:generation/status generation))
                            (= :active (:status activation) (:status grant))))
                   (some #(= module-ref
                             (select-keys % module-runtime/module-ref-keys))
                         catalog-specs))
      (fail "Core authority does not admit the pinned Module instance"
            {:error/type :module/authority-invalid
             :module/ref module-ref
             :pin (select-keys pin
                               [:catalog/id :catalog-runtime/id :generation/id
                                :activation/id :grant/id :fence])})))
   pin))

(defn authority-view
  [state record]
  (module-runtime/assert-module-record! record)
  (let [view (select-keys record authority-view-keys)]
    (assert-pin-authority! state record (module-runtime/module-ref record))
    (when-not (= authority-view-keys (set (keys view)))
      (fail "Module authority view is incomplete"
            {:error/type :module/authority-view}))
    view))

(defn projection-authority-view
  "Read-only projection authority remains available after lifecycle
   terminalization, but still proves all pinned identities and fence values."
  [state record]
  (module-runtime/assert-module-record! record)
  (assert-pin-authority! state record (module-runtime/module-ref record) false)
  (select-keys record authority-view-keys))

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
    (when (contains? (get-in state [:kernel/modules :records]) instance-id)
      (fail "Module instance identity is immutable"
            {:error/type :module/instance-duplicate
             :module/instance-id instance-id}))
    (module-runtime/assert-installed-record! host record)))

(defn- module-invariant-errors
  [host state instance-id record]
  ;; Terminal records remain durable Core data, but their executable Module
  ;; projections are quarantined. Admission checks only the Core-owned exact
  ;; envelope and identity for manual/retired records.
  (module-runtime/assert-module-record! record)
  (when-not (= instance-id (:module/instance-id record))
    (fail "Module map key differs from ModuleRecord identity"
          {:error/type :module/record-key
           :module/instance-id instance-id}))
  (if-not (= :active (:module/status record))
    []
    (do
      (module-runtime/assert-installed-record! host record)
      (let [errors
            (module-runtime/project-installed
             host (module-runtime/module-ref record) :invariants
             (:module/state record)
             (projection-authority-view state record))]
        (when-not
         (and (vector? errors)
              (every? #(and (map? %) (keyword? (:invariant %))) errors))
          (fail "Module invariant projection has an invalid grammar"
                {:error/type :module/invariant-grammar
                 :module/instance-id instance-id}))
        (mapv #(assoc % :module/instance-id instance-id) errors)))))

(defn borrower-orphan-errors
  "Pure structural closure between Module Borrowers and ModuleRecords."
  [state]
  (keep
   (fn [[borrower-id borrower]]
     (when (and (= :module (:borrower/type borrower))
                (not (contains? (get-in state [:kernel/modules :records])
                                (second borrower-id))))
       {:invariant :module/borrower-orphan
        :borrower/id borrower-id}))
   (:borrowers state)))

(defn- invariant-errors*
  [runtime-context state full-history?]
  (let [host (host! runtime-context)]
    (try
      (let [active-ids (active-instance-ids runtime-context state)
            records (if full-history?
                      (get-in state [:kernel/modules :records])
                      (select-keys (get-in state [:kernel/modules :records]) active-ids))
            _ (doseq [[instance-id record] records
                      :when (:module/transfer-manifest record)]
                (checkpoint-schema/assert-module-transfer-record!
                 runtime-context (get-in state [:kernel/modules :records]) instance-id))
            local-errors
            (mapcat (fn [[instance-id record]]
                      (module-invariant-errors
                       host state instance-id record))
                    records)
            closure-errors
            (keep
              (fn [[instance-id record]]
                (let [borrower (get-in state [:borrowers [:module instance-id]])
                      _spec (module-runtime/resolve-module-spec
                             host (module-runtime/module-ref record))
                      required-status
                      (case (:module/status record)
                        :active :live
                        :retired :released
                        :manual-reconciliation :live
                        nil)]
                  (when-not
                   (and borrower
                        (= [:module instance-id] (:borrower/id borrower))
                        (= :module (:borrower/type borrower))
                        (= (:generation/id record) (:generation/id borrower))
                        (= (:activation/id record) (:activation/id borrower))
                        (or (nil? required-status)
                            (= required-status (:status borrower))))
                    {:invariant :module/borrower-closure
                     :module/instance-id instance-id
                     :module/status (:module/status record)
                     :borrower/status (:status borrower)})))
              records)]
        (vec (concat local-errors closure-errors)))
      (catch clojure.lang.ExceptionInfo error
        [{:invariant :module/record-envelope
          :error/type (or (:error/type (ex-data error))
                          :module/record-invalid)}]))))

(defn invariant-errors
  "Complete Module validation for caller-supplied State and replay admission."
  [runtime-context state]
  (invariant-errors* runtime-context state true))

(defn runtime-invariant-errors
  "Checks the active Module frontier after an exact event transition. Durable
   active identities make this O(active); full history is checked at State and
   checkpoint admission instead."
  [runtime-context state]
  (invariant-errors* runtime-context state false))

(defn- project-record-obligations
  [host state instance-id record]
  (module-runtime/assert-installed-record! host record)
  (let [items
        (module-runtime/project-installed
         host (module-runtime/module-ref record) :obligations
         (:module/state record)
         (projection-authority-view state record))]
    (when-not (and
               (vector? items)
               (every?
                (fn [item]
                  (and (map? item)
                       (= obligation-keys (set (keys item)))
                       (some? (:obligation/id item))
                       (= :pending (:status item))
                       (pos-int? (:work/remaining item))
                       (number? (:deadline item))
                       (= :manual-reconciliation (:timeout-policy item))))
                items)
               (= (count items) (count (set (map :obligation/id items)))))
      (fail "Module obligation projection has an invalid finite grammar"
            {:error/type :module/obligation-grammar
             :module/instance-id instance-id}))
    items))

(defn- record-obligations
  [host state instance-id record]
  (let [items (project-record-obligations host state instance-id record)
        spec (module-runtime/resolve-module-spec
              host (module-runtime/module-ref record))]
    (when (and (seq items)
               (not (contains? (:control-schemas spec)
                               :module/obligation-timeout)))
      (fail "Pending Module obligations lack an executable timeout contract"
            {:error/type :module/obligation-timeout-contract
             :module/instance-id instance-id
             :module/spec-id (:module/spec-id record)
             :obligation/ids (set (map :obligation/id items))}))
    items))

(defn- live-control-contracts [spec]
  (into (sorted-map)
        (keep
         (fn [control]
           (when-let [command-schema (get (:control-schemas spec) control)]
             [control
              {:command-schema command-schema
               :reply-schema (get (:control-reply-schemas spec) control)}])))
        module-runtime/live-authority-control-types))

(defn- authority-transfer-manifest
  [host state old-record target-record]
  (let [old-id (:module/instance-id old-record)
        target-id (:module/instance-id target-record)
        old-items (project-record-obligations host state old-id old-record)
        target-spec (module-runtime/resolve-module-spec
                     host (module-runtime/module-ref target-record))
        projected (assoc-in state [:kernel/modules :records target-id] target-record)
        target-items (record-obligations host projected target-id target-record)
        old-spec (module-runtime/resolve-module-spec
                  host (module-runtime/module-ref old-record))
        old-controls (live-control-contracts old-spec)
        target-controls (live-control-contracts target-spec)]
    (when-not (= old-items target-items)
      (fail "Module upgrade changed live obligations"
            {:error/type :module/upgrade-obligation-transfer
             :module/instance-id old-id
             :before old-items :after target-items}))
    (when-not (= old-controls
                 (select-keys target-controls (keys old-controls)))
      (fail "Module upgrade does not preserve live control authority"
            {:error/type :module/upgrade-control-contract
             :module/instance-id old-id
             :required old-controls
             :target target-controls}))
    (module-runtime/assert-transfer-manifest!
     {:target/module-instance-id target-id})))

(defn obligations
  [runtime-context state]
  (let [host (host! runtime-context)]
    (vec
     (mapcat
      (fn [instance-id]
        (let [record (require-record state instance-id)]
          (mapv (fn [item]
                  {:kind :module
                   :id [instance-id (:obligation/id item)]
                   :record (assoc item :module/instance-id instance-id)})
                (record-obligations host state instance-id record))))
      (active-instance-ids runtime-context state)))))

(defn observable
  [runtime-context state]
  (let [host (host! runtime-context)]
    (into (sorted-map-by #(compare (pr-str %1) (pr-str %2)))
          (map (fn [[instance-id record]]
                 (module-runtime/assert-installed-record! host record)
                 [instance-id
                  (cond->
                   {:module/status (:module/status record)
                    :borrower/holdings
                    (select-keys
                     (get-in state [:borrowers [:module instance-id]])
                     [:lease-ids :root-ids])
                    :module/observable
                    (module-runtime/project-installed
                     host (module-runtime/module-ref record) :observable
                     (:module/state record)
                     (projection-authority-view state record))}
                    (:module/transfer-manifest record)
                    (assoc :module/transfer-manifest
                           (:module/transfer-manifest record))) ]))
          (get-in state [:kernel/modules :records]))))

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
            local-command (:module/command command)
            _ (when (contains? module-runtime/host-control-command-types
                               (:module/command-type local-command))
                (fail "Host control cannot enter through public Module commands"
                      {:error/type :module/control-command-forbidden
                       :module/command-type
                       (:module/command-type local-command)}))
            record (require-record state (:module/instance-id command))
            _ (when-not (= :active (:module/status record))
                (fail "Retired Module cannot receive commands"
                      {:error/type :module/instance-retired
                       :module/instance-id (:module/instance-id record)}))
            _ (module-runtime/assert-installed-record! host record)
            decision (module-runtime/decide-installed
                      host (module-runtime/module-ref record)
                      (:module/state record) (authority-view state record)
                      local-command)]
        (doseq [request (:kernel/requests decision)]
          (when-not (contains? platform-request-types (:request/type request))
            (fail "Module request type is not implemented by the platform"
                  {:error/type :module/capability-unsupported
                   :request/type (:request/type request)}))
          (when-not (contains? (:platform-capabilities runtime-context)
                               (:request/type request))
            (fail "Platform capability allowlist denies the Module request"
                  {:error/type :module/capability-denied
                   :request/type (:request/type request)})))
        {:events (mapv (fn [module-event]
                         {:event/type :module/emitted
                          :module/instance-id (:module/instance-id record)
                          :module/event module-event})
                       (:module/events decision))
         :kernel/requests (:kernel/requests decision)
         :module/instance-id (:module/instance-id record)
         :reply (:reply decision)})

      :module/upgrade
      (let [_ (exact-map! command upgrade-command-keys
                          :module/upgrade-command-grammar)
            old-record (require-record state (:module/instance-id command))
            _ (when-not (= :active (:module/status old-record))
                (fail "Only an active Module can upgrade"
                      {:error/type :module/instance-retired}))
            _ (when-let [intent-ids
                         (pending-child-intents
                          state (:module/instance-id old-record))]
                (fail "Module cannot upgrade with pending child Intents"
                      {:error/type :module/pending-intents
                       :intent/ids (set intent-ids)}))
            target-record (install-record runtime-context state command)
            old-borrower (get-in state
                                 [:borrowers
                                  [:module (:module/instance-id old-record)]])
            holdings? (or (seq (:lease-ids old-borrower))
                          (seq (:root-ids old-borrower)))
            _ (when (and holdings?
                         (not= (:generation/id old-record)
                               (:generation/id target-record)))
                (fail "Module holdings cannot cross Generation authority on upgrade"
                      {:error/type :module/upgrade-holdings-authority
                       :module/instance-id (:module/instance-id old-record)}))
            migrated-state (module-runtime/migrate-installed
                            host (module-runtime/module-ref old-record)
                            (module-runtime/module-ref target-record)
                            (:module/state old-record))
            target-record (assoc target-record :module/state migrated-state)
            _ (module-runtime/assert-installed-record! host target-record)
            transfer (authority-transfer-manifest
                      host state old-record target-record)
            upgrade-event {:event/type :module/upgraded
                           :module/instance-id (:module/instance-id old-record)
                           :module/record target-record
                           :module/transfer-manifest transfer}]
        {:events [upgrade-event]
         :reply {:module/instance-id (:module/instance-id target-record)
                 :previous/module-instance-id
                 (:module/instance-id old-record)
                 :module/status :active}})

      :module/retire
      (let [_ (exact-map! command retire-command-keys
                          :module/retire-command-grammar)
            record (require-record state (:module/instance-id command))]
        (when-not (contains? #{:active :manual-reconciliation}
                             (:module/status record))
          (fail "Module is already retired"
                {:error/type :module/instance-retired}))
        (when-let [intent-ids (pending-child-intents state
                                                     (:module/instance-id record))]
          (fail "Module cannot retire with pending child Intents"
                {:error/type :module/pending-intents
                 :intent/ids (set intent-ids)}))
        (when-let [pending (seq (record-obligations
                                 host state (:module/instance-id record) record))]
          (fail "Module cannot retire with pending local obligations"
                {:error/type :module/pending-obligations
                 :obligation/ids (set (map :obligation/id pending))}))
        {:events [{:event/type :module/retired
                   :module/instance-id (:module/instance-id record)
                   :reason (:reason command)}]
         :reply {:module/instance-id (:module/instance-id record)
                 :module/status :retired}})

      (fail "Unknown generic Module command"
            {:error/type :module/command-type :command/type command-type}))))

(defn- evolve-local-events
  [host state instance-id module-events]
  (reduce
   (fn [projected module-event]
     (let [record (require-record projected instance-id)
           local-state
           (module-runtime/evolve-installed
            host (module-runtime/module-ref record) (:module/state record)
            module-event)]
       (assoc-in projected [:kernel/modules :records instance-id :module/state]
                 local-state)))
   state module-events))

(defn decide-timeout
  "Terminalizes one due Module obligation into explicit Manual reconciliation.
   Projection authority is historical, so revoked authority cannot strand it."
  [runtime-context state command]
  (let [host (host! runtime-context)
        expected-keys (if (contains? command :reason)
                        #{:command/type :kind :id :now :reason}
                        #{:command/type :kind :id :now})
        _ (exact-map! command expected-keys
                      :module/progress-timeout-command-grammar)
        _ (when-not (= :module (:kind command))
            (fail "Module timeout requires Module kind"
                  {:error/type :module/progress-timeout-kind}))
        [instance-id obligation-id :as id] (:id command)
        _ (when-not (and (vector? id) (= 2 (count id)))
            (fail "Module timeout identity is inexact"
                  {:error/type :module/progress-timeout-id :id id}))
        now (:now command)
        _ (when-not (number? now)
            (fail "Module timeout requires explicit logical time"
                  {:error/type :progress/invalid-now :now now}))
        record (require-record state instance-id)
        _ (when-not (contains? #{:active :manual-reconciliation}
                               (:module/status record))
            (fail "Module obligation is already terminal"
                  {:error/type :progress/already-terminal :kind :module :id id}))
        before-items (record-obligations host state instance-id record)
        obligation (some #(when (= obligation-id (:obligation/id %)) %)
                         before-items)
        _ (when-not obligation
            (fail "Module obligation is already terminal"
                  {:error/type :progress/already-terminal :kind :module :id id}))
        deadline (:deadline obligation)
        reason (or (:reason command) :deadline-exceeded)]
    (when (< now deadline)
      (fail "Module obligation has not reached its deadline"
            {:error/type :progress/not-due :kind :module :id id
             :now now :deadline deadline}))
    (let [decision
          (module-runtime/decide-installed-control
           host (module-runtime/module-ref record) (:module/state record)
           (projection-authority-view state record)
           {:module/command-type :module/obligation-timeout
            :module/payload {:obligation/id obligation-id :now now
                             :deadline deadline
                             :timeout-policy :manual-reconciliation
                             :reason reason}})
          _ (when (seq (:kernel/requests decision))
              (fail "Obligation timeout handler may not emit Kernel requests"
                    {:error/type :module/timeout-request-forbidden}))
          local-events (:module/events decision)
          projected (evolve-local-events host state instance-id local-events)
          projected-record (require-record projected instance-id)
          after-items (record-obligations host projected instance-id
                                          projected-record)
          before-other (into {} (map (juxt :obligation/id identity))
                             (remove #(= obligation-id (:obligation/id %))
                                     before-items))
          after-by-id (into {} (map (juxt :obligation/id identity)) after-items)
          invariant-errors
          (module-invariant-errors host projected instance-id projected-record)]
      (when-not (= before-other after-by-id)
        (fail "Module timeout did not terminalize exactly one obligation"
              {:error/type :module/timeout-not-local
               :module/instance-id instance-id
               :obligation/id obligation-id
               :expected/remaining before-other :actual/remaining after-by-id}))
      (when (seq invariant-errors)
        (fail "Module timeout would violate a Module invariant"
              {:error/type :module/timeout-invariant-failed
               :module/instance-id instance-id
               :invariant/errors invariant-errors}))
      {:events
       (conj
        (mapv (fn [module-event]
                {:event/type :module/emitted
                 :module/instance-id instance-id
                 :module/event module-event})
              local-events)
        {:event/type :progress/timed-out
         :kind :module :id id :now now :deadline deadline
         :timeout-policy :manual-reconciliation :reason reason})
         :reply {:kind :module :id [instance-id obligation-id]
                 :status :manual-reconciliation}})))

(defn- signal-route
  [state requested-id]
  (loop [instance-id requested-id seen #{}]
    (when (contains? seen instance-id)
      (fail "Module successor manifest contains a cycle"
            {:error/type :module/successor-cycle
             :module/instance-id requested-id}))
    (let [record (require-record state instance-id)]
      (cond
        (= :active (:module/status record)) record
        (and (= :retired (:module/status record))
             (:module/transfer-manifest record))
        (recur (get-in record [:module/transfer-manifest
                               :target/module-instance-id])
               (conj seen instance-id))
        :else
        (fail "Retired Module cannot receive signals"
              {:error/type :module/instance-retired
               :module/instance-id requested-id})))))

(defn decide-signal
  "Admits one subject-bound signal after Coordinator proved trusted ingress."
  [runtime-context state command]
  (let [host (host! runtime-context)
        _ (exact-map! command signal-command-keys
                      :module/signal-command-grammar)
        _ (when-not (true? (:module/trusted-boundary? command))
            (fail "Module signal lacks trusted ingress provenance"
                  {:error/type :module/signal-trusted-ingress-required}))
        _ (exact-map! (:signal/subject command) signal-subject-keys
                      :module/signal-subject-grammar)
        requested-record (require-record state (:module/instance-id command))
        record (signal-route state (:module/instance-id command))
        expected-subject (select-keys requested-record signal-subject-keys)
        _ (when-not (= expected-subject (:signal/subject command))
            (fail "Trusted signal subject does not match Module authority"
                  {:error/type :module/signal-subject-mismatch
                   :expected expected-subject
                   :actual (:signal/subject command)}))
        decision
        (module-runtime/decide-installed-control
         host (module-runtime/module-ref record) (:module/state record)
         (authority-view state record)
         {:module/command-type :module/trusted-signal
          :module/payload
          {:signal/type (:signal/type command)
           :signal/subject (:signal/subject command)
           :signal/payload (:signal/payload command)}})]
    (when (seq (:kernel/requests decision))
      (fail "Trusted signal handler may not bypass request mediation"
            {:error/type :module/signal-request-forbidden}))
    {:events (mapv (fn [module-event]
                     {:event/type :module/emitted
                      :module/instance-id (:module/instance-id record)
                      :module/event module-event})
                   (:module/events decision))
     :reply (:reply decision)}))

(declare evolve notification-failure-event preflight-notification-events!)

(defn lifecycle-notifications
  "Computes one bounded, ordered notification suffix. Each notification is
   fully preflighted against the suffix accepted so far; failure quarantines
  only that Module and cannot veto the base Core authority transition."
  [runtime-context state base-events]
  (let [host (host! runtime-context)
        jobs
        (vec
         (for [instance-id (active-instance-ids runtime-context state)
               :let [record (require-record state instance-id)]
               :let [subscriptions
                     (module-runtime/installed-subscriptions
                      host (module-runtime/module-ref record))]
               base-event base-events
               :when (contains? subscriptions (:event/type base-event))]
           [instance-id base-event]))]
    (:events
     (reduce
      (fn [{projected :state accepted :events :as result}
           [instance-id base-event]]
        (let [record (require-record projected instance-id)]
          (if-not (= :active (:module/status record))
            result
            (let [subject-id
                  (or (:generation/id base-event)
                      (:activation/id base-event)
                      (:grant/id base-event)
                      (:intent/id base-event)
                      (:receipt/id base-event))]
              (try
                (let [decision
                      (module-runtime/decide-installed-control
                       host (module-runtime/module-ref record)
                       (:module/state record) (authority-view projected record)
                       {:module/command-type :module/lifecycle-notification
                        :module/payload
                        {:event/type (:event/type base-event)
                         :subject/id subject-id
                         :subject/fence (:fence record)}})
                      _ (when (seq (:kernel/requests decision))
                          (fail "Lifecycle handler may not bypass request mediation"
                                {:error/type
                                 :module/lifecycle-request-forbidden}))
                      candidates
                      (mapv (fn [module-event]
                              {:event/type :module/emitted
                               :module/instance-id instance-id
                               :module/event module-event})
                            (:module/events decision))
                      checked (preflight-notification-events!
                               runtime-context projected instance-id candidates)]
                  {:state (:state checked)
                   :events (into accepted (:events checked))})
                (catch Exception error
                  (let [failure
                        (notification-failure-event
                         instance-id :lifecycle subject-id error)]
                    {:state (evolve runtime-context projected failure)
                     :events (conj accepted failure)})))))))
      {:state state :events []}
      jobs))))

(defn- notification-failure-event
  [instance-id notification-type subject-id error]
  {:event/type :module/notification-failed
   :module/instance-id instance-id
   :notification/type notification-type
   :subject/id subject-id
   :error/type (or (:error/type (ex-data error)) :module/handler-failure)})

(defn- preflight-notification-events!
  "Runs a complete ordered Module event suffix before it joins a Core batch.
   This checks evolve, local-state schema, and Module invariants; any failure
   is replaced by one observable notification-failed event."
  [runtime-context state instance-id events]
  (let [host (host! runtime-context)
        projected (reduce #(evolve runtime-context %1 %2) state events)
        record (require-record projected instance-id)
        errors (module-invariant-errors host projected instance-id record)]
    (when (seq errors)
      (fail "Module notification would violate a Module invariant"
             {:error/type :module/notification-invariant-failed
              :module/instance-id instance-id
             :invariant/errors errors}))
    {:state projected :events events}))

(defn receipt-notifications
  "Routes a verified Receipt only through its Kernel-derived Module correlation."
  [runtime-context state base-events]
  (let [host (host! runtime-context)]
    (vec
     (mapcat
      (fn [base-event]
        (when (= :receipt/recorded (:event/type base-event))
          (let [receipt (:receipt base-event)
                intent (get-in state [:intents (:intent/id receipt)])
                correlation (:module/correlation intent)]
            (when correlation
              (let [instance-id (:module/instance-id correlation)
                    record (require-record state instance-id)
                    _ (when-not
                       (= (select-keys correlation
                                       [:module/spec-id :module/version])
                          (select-keys record
                                       [:module/spec-id :module/version]))
                        (fail "Receipt correlation no longer names its exact Module"
                              {:error/type :module/receipt-correlation-mismatch
                               :module/instance-id instance-id}))
                    control-command
                    {:module/command-type :module/receipt-delivery
                     :module/payload
                     {:receipt/id (:receipt/id receipt)
                      :intent/id (:intent/id receipt)
                      :operation/id (:operation/id receipt)
                      :status (:status receipt)
                      :correlation/key (:correlation/key correlation)}}]
                (try
                  (let [decision
                        (module-runtime/decide-installed-control
                         host (module-runtime/module-ref record)
                         (:module/state record)
                         (projection-authority-view state record)
                         control-command)]
                    (when (seq (:kernel/requests decision))
                      (fail "Receipt handler may not bypass request mediation"
                            {:error/type :module/receipt-request-forbidden}))
                    (:events
                     (preflight-notification-events!
                      runtime-context state instance-id
                      (mapv (fn [module-event]
                              {:event/type :module/emitted
                               :module/instance-id instance-id
                               :module/event module-event})
                            (:module/events decision)))))
                  (catch Exception error
                    [(notification-failure-event
                      instance-id :receipt (:receipt/id receipt) error)])))))))
      base-events))))

(defn evolve
  [runtime-context state event]
  (let [host (host! runtime-context)
        event-body (dissoc event :event/id :event/schema)
        prior-active (get-in state [:kernel/modules :active-ids])
        next-state
        (case (:event/type event)
          :module/installed
          (let [_ (exact-map! event-body installed-event-keys
                              :module/installed-event-grammar)
                record (:module/record event)]
            (module-runtime/assert-installed-record! host record)
            (let [instance-id (:module/instance-id record)]
              (-> state
                  (assoc-in [:kernel/modules :records instance-id] record)
                  (assoc-in [:borrowers [:module instance-id]]
                            {:borrower/id [:module instance-id]
                             :borrower/type :module
                             :generation/id (:generation/id record)
                             :activation/id (:activation/id record)
                             :lease-ids #{} :root-ids #{} :status :live}))))

          :module/emitted
          (let [_ (exact-map! event-body emitted-event-keys
                              :module/emitted-event-grammar)
                instance-id (:module/instance-id event)
                record (require-record state instance-id)
                local-state (module-runtime/evolve-installed
                             host (module-runtime/module-ref record)
                             (:module/state record) (:module/event event))]
            (assoc-in state [:kernel/modules :records instance-id :module/state]
                      local-state))

          :module/upgraded
          (let [transfer (:module/transfer-manifest event)
                _ (exact-map! event-body upgraded-transfer-event-keys
                              :module/upgraded-event-grammar)
                old-id (:module/instance-id event)
                new-record (:module/record event)
                new-id (:module/instance-id new-record)
                old-record (require-record state old-id)
                old-borrower (get-in state [:borrowers [:module old-id]])
                holdings (select-keys old-borrower [:lease-ids :root-ids])]
            (when-not (= :active (:module/status old-record))
              (fail "Only an active Module can evolve an upgrade"
                    {:error/type :module/instance-retired
                     :module/instance-id old-id}))
            (module-runtime/assert-transfer-manifest! transfer)
            (when-not (= new-id (:target/module-instance-id transfer))
              (fail "Upgrade event differs from its transfer manifest"
                    {:error/type :module/upgrade-transfer-mismatch
                     :module/instance-id old-id}))
            (module-runtime/assert-installed-record! host new-record)
            (-> (assoc-in state
                          [:kernel/modules :records old-id :module/status]
                          :retired)
                (assoc-in [:kernel/modules :records old-id
                           :module/transfer-manifest] transfer)
                (assoc-in [:borrowers [:module old-id] :status] :released)
                (assoc-in [:kernel/modules :records new-id] new-record)
                (assoc-in [:borrowers [:module new-id]]
                          {:borrower/id [:module new-id]
                           :borrower/type :module
                           :generation/id (:generation/id new-record)
                           :activation/id (:activation/id new-record)
                           :lease-ids (:lease-ids holdings)
                           :root-ids (:root-ids holdings) :status :live})))

          :module/retired
          (let [_ (exact-map! event-body retired-event-keys
                              :module/retired-event-grammar)
                instance-id (:module/instance-id event)]
            (require-record state instance-id)
            (-> state
                (assoc-in [:kernel/modules :records instance-id :module/status] :retired)
                (assoc-in [:borrowers [:module instance-id] :status] :released)))

          :module/borrower-updated
          (let [_ (exact-map! event-body borrower-event-keys
                              :module/borrower-event-grammar)
                instance-id (:module/instance-id event)
                record (require-record state instance-id)]
            (when-not (contains? #{:active :manual-reconciliation}
                                 (:module/status record))
              (fail "Retired Module cannot update its Borrower"
                    {:error/type :module/instance-retired}))
            (-> state
                (assoc-in [:borrowers [:module instance-id] :lease-ids]
                          (:lease-ids event))
                (assoc-in [:borrowers [:module instance-id] :root-ids]
                          (:root-ids event))))

          :progress/timed-out
          (let [_ (exact-map! event-body progress-timeout-event-keys
                              :module/progress-timeout-event-grammar)
                [instance-id obligation-id] (:id event)
                record (require-record state instance-id)]
            (when-not (and (= :module (:kind event))
                           (contains? #{:active :manual-reconciliation}
                                      (:module/status record))
                           (= :manual-reconciliation (:timeout-policy event)))
              (fail "Module timeout event is not an admitted terminalization"
                    {:error/type :module/progress-timeout-event-invalid}))
            (when (some #(= obligation-id (:obligation/id %))
                        (record-obligations host state instance-id record))
              (fail "Module timeout event precedes local terminalization"
                    {:error/type :module/progress-timeout-not-terminalized
                     :module/instance-id instance-id
                     :obligation/id obligation-id}))
            state)

          :module/notification-failed
          (let [_ (exact-map! event-body notification-failed-event-keys
                              :module/notification-failed-event-grammar)
                instance-id (:module/instance-id event)
                _record (require-record state instance-id)
                failure-id (canonical/content-id :module-notification-failure
                                                 event-body)]
            (cond-> (assoc-in state [:errors failure-id]
                              (dissoc event-body :event/type))
              (= :lifecycle (:notification/type event))
              (assoc-in [:kernel/modules :records instance-id :module/status]
                        :manual-reconciliation)))

          (fail "Unknown generic Module event"
                {:error/type :module/event-type :event/type (:event/type event)}))
        next-active
        (case (:event/type event)
          :module/installed
          (conj prior-active (get-in event [:module/record :module/instance-id]))
          :module/upgraded
          (-> prior-active
              (disj (:module/instance-id event))
              (conj (get-in event [:module/record :module/instance-id])))
          :module/retired (disj prior-active (:module/instance-id event))
          :module/notification-failed prior-active
          :progress/timed-out
          (let [instance-id (first (:id event))]
            (if (contains?
                 #{:active :manual-reconciliation}
                 (get-in next-state
                         [:kernel/modules :records instance-id :module/status]))
              prior-active
              (disj prior-active instance-id)))
          prior-active)
        prior-history (get-in state [:kernel/modules :history-root])
        retired-id (case (:event/type event)
                     :module/retired (:module/instance-id event)
                     :module/upgraded (:module/instance-id event)
                     nil)
        next-history
        (if retired-id
          (checkpoint-schema/add-module-history-record
           prior-history retired-id
           (get-in next-state [:kernel/modules :records retired-id]))
          prior-history)]
    (-> next-state
        (assoc-in [:kernel/modules :active-ids] next-active)
        (assoc-in [:kernel/modules :history-root] next-history))))
