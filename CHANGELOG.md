# Change Log

## [Unreleased]

### Added

- Code-as-data Program, fixed Catalog macro, Revision, Build, Root and Blob models.
- Deterministic Contribution Refold and immutable Journal-driven kernel state.
- Generation cutover, Borrow Graph, Lease, Process, Intent, Receipt and Recovery.
- Workspace, Process and candidate database branch boundary adapters.
- Provider wiring, Stable Broker, reducers, migrations and Outbox orchestration.
- SCI sandbox, worker bridge, Agent Proposal validation and three case studies.
- Merkle Delta Refold, disk Root/Blob GC, torn-tail Journal and application-log recovery.
- Resumable per-step Recovery Graphs, lifecycle handoff/supervision and Transition resume.
- Idempotent Reducer orchestration, multi-version watermarks and explicit rollback policy.
- Crash-safe Outbox reconciliation plus independently retryable compensation operations.
- Catalog-only symbol resolution, normalized tagged literals and executable,
  content-verified SCI function artifacts.
- Generic per-target Fold caches/Delta updates and deterministic empty Merkle roots.
- Receipt-backed Lease acquisition, durable physical release receipts, dependency-order
  release, retry backoff/limits and release alerts.
- Coordinator bootstrap supervisor for pending effects, transitions, recovery graphs,
  outbox work, orphan resources and draining generations.
- Atomic Workspace head manifests, Adapter observational-equivalence contracts and
  atomically switched Stable Broker roots.
- Explicit State Mode retirement/re-derivation, runtime telemetry and constrained
  Worker launcher contracts with bounded transport.

## [0.1.0] - 2026-08-15

### Added

- Initial architecture implementation.

[Unreleased]: https://github.com/ca.jhuo/cordure/compare/0.1.0...HEAD
[0.1.0]: https://github.com/ca.jhuo/cordure/releases/tag/0.1.0
