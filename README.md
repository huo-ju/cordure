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
clj-kondo --lint src test dev
clojure -M:demo -m ca.jhuo.harness.headless-harness-demo
```

See the [Harness project README](harness/README.md) for the plugin, bundle,
Agent state-machine, replay, and driver contracts.
