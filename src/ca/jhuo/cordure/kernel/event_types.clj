(ns ca.jhuo.cordure.kernel.event-types
  "Closed durable event alphabet shared by Kernel evolution and Journal ingress.")

(def event-types
  #{:audit/recorded :broker/request-begun :broker/request-completed
    :broker/route-deleted :broker/route-published :build/registered
    :catalog/trust-root-configured :catalog/trusted :checkpoint/anchored
    :command/cancelled :command/completed :command/issued :command/manual
    :command/result-delivery-reserved :command/result-delivered :command/result-manual
    :effect-receipt/claimed :generation/activated :generation/draining
    :generation/failed :generation/ready :generation/release-abandoned
    :generation/release-blocked :generation/release-confirmed
    :generation/release-finalized :generation/release-planned
    :generation/release-retry-planned :generation/released :generation/retained
    :generation/revoked :generation/staged :grant/registered :intent/created
    :intent/dispatched :intent/manual :lease/acquired :lease/health-changed
    :lease/owner-attached :lease/owner-detached :lease/readiness-recorded
    :lease/release-planned :lease/release-result :lease/released
    :outbox/commit-begun :outbox/compensation-intent-created
    :outbox/compensation-planned :outbox/compensation-recorded :outbox/discarded
    :outbox/result-recorded :outbox/staged :process/registered
    :process/start-reserved :process/status-changed :process/task-begun
    :process/task-cancelled :process/task-completed :program/registered
    :progress/timed-out :receipt/recorded :recovery/completed :recovery/manual
    :recovery/planned :recovery/step-recorded :recovery/step-reserved
    :module/borrower-updated :module/emitted :module/installed
    :module/notification-failed :module/retired :module/upgraded
    :request/committed :run/begun :run/cancelled :run/completed :stream/closed
    :stream/opened :transition/planned :transition/status-changed})

(def lifecycle-subscription-types
  "Closed Core authority-transition alphabet visible to Module lifecycle
   handlers. Receipt, Module control, request, and effect events are excluded."
  #{:generation/activated
    :generation/draining
    :generation/failed
    :generation/released
    :generation/retained
    :generation/revoked})
