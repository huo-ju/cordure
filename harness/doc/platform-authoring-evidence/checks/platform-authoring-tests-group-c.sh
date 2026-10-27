#!/usr/bin/env bash
set -euo pipefail
clojure -M:test:integration -m cognitect.test-runner -d test -d integration -n ca.jhuo.harness.identity-integration-test -n ca.jhuo.harness.management-integration-test -n ca.jhuo.harness.pure-tool-integration-test -n ca.jhuo.harness.worker-integration-test 2>&1 | tee target/platform-authoring-tests-group-c.log
