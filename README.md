# ca.jhuo/cordure

Cordure is the Clojure implementation of
`doc/code-as-data-architecture-v0.2.zh.md`, derived from the composability model
in `doc/paper.pdf`.

Implemented architecture layers:

- content-addressed Program, Revision, Build, Root and Blob stores;
- safe EDN reading, canonicalization, dependency validation and Proposal patches;
- Owner Contributions, per-target Fold caches, deterministic Delta add/remove and
  full/incremental differential verification;
- immutable `decide`/`evolve`, fsync Journal batches, Checkpoints and replay;
- Generation/Activation cutover, rollback, retention, Run pinning and Borrow Graph;
- durable Intent/Receipt dispatch, Receipt-backed Leases, release retry policy,
  recovery tokens and Recovery Graphs;
- COW Workspace, managed OS Process and candidate database branch adapters;
- Lease, Process drain/revoke/fence, provider wiring, scopes, Adapter observational
  equivalence and atomically published Stable Broker routes;
- pure Reducers, application logs, State Plans, migrations and writer fencing;
- idempotent Reducer inputs, crash replay, multi-version watermarks and explicit
  shared-state rollback policies;
- Candidate sinks and production Outbox commit/reconcile/compensation states;
- restricted SCI evaluation, content-verified function artifacts, bounded Worker
  transport, protected Agent Proposals and trusted sealed evaluation;
- replay-and-reconcile startup supervision for Intents, Transitions, Recovery,
  Outbox, Orphans and draining Generations;
- executable Cordis-like, Koishi-like and Agent-Harness-like case studies.

The phase-by-phase Gate evidence and the intentionally open external-system
assumptions are recorded in
[`doc/implementation-status-v0.2.zh.md`](doc/implementation-status-v0.2.zh.md).

The reference model under `reference-paper-model/` is isolated from production
namespaces. SCI provides the language boundary; hostile code must additionally run
through the separate worker in an OS/container sandbox with externally configured
CPU, memory, filesystem and network limits.

```clojure
(require '[ca.jhuo.cordure :as cordure])

(def log (cordure/memory-journal))
(def runtime (cordure/coordinator log))
(cordure/inspect-kernel runtime)
```

Run verification:

```shell
clojure -T:build test
clojure -T:build ci
```
