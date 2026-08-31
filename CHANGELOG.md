# Change Log

## [Unreleased]

### Changed

- Replaced the v0.3 orchestration platform with the v0.4 functional kernel.
- Made immutable Program compilation, Generation evaluation, and full Refold the
  complete public programming model.
- Added immutable RuntimeBundle preparation and execution through
  `prepare-runtime` and `run-runtime`, including all-component handler preflight,
  Root construction, code-version pinning, and direct Var rejection.
- Reduced the public API to `compile-program`, `run`, `refold`,
  `prepare-runtime`, and `run-runtime`; trusted handler and fold registries are
  always explicit values.
- Added a tested Chinese tutorial covering the functional model, runtime
  switching, errors, effect boundaries, and an observable-semantics comparison
  with Cordis.

### Removed

- Journal, Checkpoint, lifecycle, recovery, external-resource, security,
  deployment, Module, evidence, reference-model, and compatibility subsystems.
- SCI and the reference-model test path.

## [0.1.0] - 2026-08-15

The original code-as-data runtime platform remains available in Git history.

[Unreleased]: https://github.com/ca.jhuo/cordure/compare/0.1.0...HEAD
[0.1.0]: https://github.com/ca.jhuo/cordure/releases/tag/0.1.0
