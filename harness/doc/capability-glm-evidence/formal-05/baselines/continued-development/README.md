# Cordure Workspace

This repository is a workspace containing two independent Clojure project
roots:

- [`cordure/`](cordure/) is the pure functional kernel and publishes the
  `ca.jhuo/cordure` artifact.
- [`harness/`](harness/) is a dynamic Agent/plugin system built on the kernel.

The dependency direction is deliberately one-way:

```text
ca.jhuo.harness.*  ──public façade──>  ca.jhuo.cordure
```

Cordure does not depend on Harness, and the Cordure JAR contains no Harness
code. Each directory has its own `deps.edn`, source tree, tests, commands, and
project root. The workspace root has no production source or aggregate build.

## Cordure kernel

```shell
cd cordure
clojure -T:build test
clojure -T:build ci
clojure -M:demo -m ca.jhuo.cordure.order-demo
```

See the [Cordure project README](cordure/README.md) for its API and scope.

## Headless Harness

```shell
cd harness
clojure -M:test -m cognitect.test-runner
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev integration resources
clojure -M:demo -m ca.jhuo.harness.headless-harness-demo
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-example build
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-example reuse
```

See the [Harness project README](harness/README.md) for the plugin, bundle,
Agent state-machine, replay, and driver contracts.
The [P2 implementation record](harness/doc/p2-implementation-status.zh.md)
covers persistent packages, isolated workers, publication, and restart tests.
Worker integration tests require Linux with a systemd user manager, cgroup v2,
and bubblewrap. Real-model runs, source provenance, CLI rollback, and the full
crash matrix are recorded in the [P2.5—P2.6 validation report](harness/doc/p2-real-model-validation.zh.md).
P2 is pinned at commit `85131c1`. The [P3 plan](harness/doc/self-improving-harness-development-plan-p3.zh.md)
covers trusted task contracts, coexisting namespace/EDN tools, independent
upgrades, local rollback, and real repository tasks.
The [P3 validation report](harness/doc/p3-implementation-status.zh.md) records
56 tests with 590 assertions, five successful real-model tasks, exact candidate
provenance, token usage, and CLI rollback without model calls.
The [P4 implementation plan](harness/doc/self-improving-harness-development-plan-p4.zh.md)
compares DeepSeek Harness and pi source code and plans workspace tools, a tested
coding loop, and general pure tool packages.
P4.1–P4.2 now provide seven Clojure coding tools and an offline loop using real
file edits and Clojure test processes; see the [P4 implementation record](harness/doc/p4-implementation-status.zh.md).
The first [real-model coding pilot](harness/doc/coding-agent-capability-pilot-results.zh.md)
passed the configuration repair task and caught a rollback regression in the CLI
task. A targeted repair of that experimental patch subsequently passed the unit
suite and independent CLI checks. The [full DeepSeek coding evaluation](harness/doc/coding-agent-capability-full-results.zh.md)
has now completed all 18 planned runs. The frozen scorer accepted 8; an evidence
review corrected one missed log-reading path, bringing the total to 9. The
per-case acceptance threshold remains unmet. General pure tool packages remain pending.

Local GLM is available through the `openai-compatible` provider. The
[GLM run profile](harness/config/local-glm.edn) selects `GLM-5.3-Flash-EXL3`,
disables task and model budgets, and leaves the output token limit to the service.
See the [Harness setup and evaluation commands](harness/README.md) for configuration
and the command isolation limits that still apply. The
[GLM evaluation](harness/doc/coding-agent-capability-glm-results.zh.md) completed
18 task results, with 18/18 passing; the per-case functional threshold is met.
C4 includes restarts after an external interruption, and C5 uses supplementary runs
after a launcher environment correction. The original errors are retained, so strict
full-cohort acceptance remains unmet. The revised baseline passed 141 tests with
1,155 assertions; the subsequent clarification of per-command `/tmp` lifetime also
passed the full Harness suite.
