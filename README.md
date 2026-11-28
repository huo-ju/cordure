# Cordure Workspace

This repository contains two independent Clojure projects and a local browser
workbench:

- [`cordure/`](cordure/) is the pure functional kernel and publishes the
  `ca.jhuo/cordure` artifact.
- [`harness/`](harness/) is a dynamic Agent/plugin system built on the kernel.
- [`workbench/`](workbench/) is a local browser interface backed by one persistent
  Harness RPC process. It requires Node.js 22+ and has no runtime npm dependencies.

The dependency direction is deliberately one-way:

```text
ca.jhuo.harness.*  ──public façade──>  ca.jhuo.cordure
```

Cordure does not depend on Harness, and the Cordure JAR contains no Harness
code. Each Clojure directory has its own `deps.edn`, source tree, tests, commands, and
project root. The workspace root has no production source or aggregate build.

## Local workbench

Copy and configure [the example](workbench/config.example.edn), then run from this root:

```shell
node workbench/server.mjs --config /absolute/path/config.edn --port 8766
```

Open the connection link printed in the terminal. Browser refreshes preserve the
running host and tasks. See the [workbench guide](workbench/README.md) for session
controls, plugin removal, services, background jobs, migration and validation.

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
clj-kondo --lint src test dev/ca integration resources
clojure -M:demo -m ca.jhuo.harness.headless-harness-demo
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-example build
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-example reuse
```

See the [Harness project README](harness/README.md) for the plugin, bundle,
Agent state-machine, replay, and driver contracts.
The [P2 implementation record](harness/doc/p2-implementation-status.zh.md)
covers persistent packages, isolated workers, publication, and restart tests.
Worker integration tests require Linux with systemd 254 or newer, a user manager,
cgroup v2, and bubblewrap. Real-model runs, source provenance, CLI rollback, and the full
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
[latest GLM acceptance](harness/doc/coding-agent-capability-glm-acceptance.zh.md) completed all 18 original runs,
with 17/18 passing. The per-case functional threshold is met, and strict
full-cohort acceptance passed. The runner now pins the executable path and digest
and preserves literal command arguments through systemd. The validated baseline
passed 145 tests with 1,195 assertions; source identity checks tie those results
to the executed baseline. The [earlier GLM evaluation](harness/doc/coding-agent-capability-glm-results.zh.md)
retains its interruption, supplementary runs, and original errors.
