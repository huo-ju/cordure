# ca.jhuo/cordure

Cordure v0.4 is a small functional kernel for compiling immutable component
Programs, evaluating one Generation, rebuilding Roots from owner-indexed
Contributions, and preparing those values as one immutable RuntimeBundle.

The low-level API owns three operations:

- `compile-program` validates Provider bindings and builds a closed, acyclic
  Generation with one execution plan per entry;
- `run` evaluates an entry's transitive dependencies once per Run and injects
  dependency values under the consumer's local names;
- `refold` deterministically orders Contributions, groups them by target, calls
  each declared fold, and assembles the Root.

For an application-level version boundary, `prepare-runtime` compiles the
Program, preflights every component handler without invoking it, performs the
full Refold, and returns a RuntimeBundle. `run-runtime` always takes its
Generation and handler registry from that same bundle. Applications may replace
an atom containing the whole bundle, while old callers keep using the old value.

Handlers and folds are trusted functions supplied in explicit registries. Their
purity, termination, resource use, and external effects remain the application's
responsibility. A compiler-produced Generation contains no functions. A snapshot
round-trip is supported only when the caller also restricts Contributions and
Root values to EDN; the kernel does not validate that restriction. A
RuntimeBundle contains registries and functions and is therefore not an EDN
snapshot. Direct Vars are rejected for referenced handlers and folds because a
mutable Var root would not pin a code version.

The kernel contains no ambient registry, I/O, threads, lifecycle state, Journal,
Checkpoint, retry, sandbox, deployment protocol, or crash-recovery guarantee.

## Example

```clojure
(require '[ca.jhuo.cordure :as cordure]
         '[ca.jhuo.cordure.examples :as examples]
         '[clojure.edn :as edn])

(def generation (cordure/compile-program examples/program-v1))

(cordure/run generation
             examples/handler-registry
             :application
             {:request/id "readme"})
;; => {:application/repository
;;     {:repository/database
;;      {:database/version 1, :request {:request/id "readme"}}}}

(def root
  (cordure/refold examples/target-specs
                  examples/fold-registry
                  examples/contributions))
;; => {:routes {"/" :home, "/admin" :admin},
;;     :hooks [:start-a :start-b], :empty []}

(def snapshot {:generation generation
               :contributions examples/contributions
               :root root})

(= snapshot (edn/read-string (pr-str snapshot)))
;; => true
```

[`ca.jhuo.cordure.examples/run-example`](src/ca/jhuo/cordure/examples.clj)
also demonstrates two coexisting immutable Generations and multiple entries.

Prepare two complete runtime versions and switch them at the application edge:

```clojure
(def old-bundle
  (cordure/prepare-runtime examples/runtime-options-v1))

(def new-bundle
  (cordure/prepare-runtime examples/runtime-options-v2))

(def current-runtime (atom old-bundle))

(cordure/run-runtime @current-runtime :application {:request/id "before"})
;; database/version => 1

(reset! current-runtime new-bundle)

(cordure/run-runtime @current-runtime :application {:request/id "after"})
;; database/version => 2

(cordure/run-runtime old-bundle :application {:request/id "still-old"})
;; database/version => 1
```

The atom is application state, not kernel state. `run-runtime` validates a
manually assembled bundle before evaluating, but does not execute folds again
and therefore cannot prove that a hand-written Root value is the fold output.
Prefer `prepare-runtime` as the bundle constructor.

## Tutorial

The [Chinese functional-kernel tutorial](doc/cordure-functional-kernel-tutorial.zh.md)
starts from a one-component Program and progresses through dependency injection,
multiple entries, shared dependencies, Contributions, owner removal,
RuntimeBundle switching, error contracts, and external-effect adapters. Its
executable calls use the tested examples in this repository.

The [Chinese hands-on order demo](doc/order-demo-tutorial.zh.md) adds a runnable
application scenario under `dev/`. It demonstrates explicit Provider replacement,
same-key handler replacement through RuntimeBundle switching, owner removal and
full Refold, and application-level replay with EDN snapshot round-trips.

The [`harness/`](../harness/) directory is an independent downstream sibling
system that depends on Cordure's public façade. It is not part of the Cordure
namespace or JAR. It composes dynamic plugins and pins one immutable bundle per
Agent turn. Run its independent deterministic model-tool-model demo with:

```shell
cd ../harness
clojure -M:demo -m ca.jhuo.harness.headless-harness-demo
```

## Scope

Program components use keyword ids, keyword handler keys, `:requires` maps from
local dependency names to interfaces, and `:provides` sets. Dependencies are
required and select exactly one Provider, either by explicit `:wiring` or unique
inference. Optional/many dependencies, lifecycle resources, asynchronous
evaluation, persistent stores, hostile-input validation, and snapshot migrations
are deliberately outside v0.4.

The public façade contains five entry points: `compile-program`, `run`,
`refold`, `prepare-runtime`, and `run-runtime`.

Run all verification gates and build the JAR:

```shell
clojure -T:build test
clj-kondo --lint src test
clojure -T:build namespace-load
clojure -T:build architecture
clojure -T:build ci
git diff --check
```

The current implementation status and known limitations are recorded in
[`doc/functional-kernel-implementation-status-v0.4.zh.md`](doc/functional-kernel-implementation-status-v0.4.zh.md).
