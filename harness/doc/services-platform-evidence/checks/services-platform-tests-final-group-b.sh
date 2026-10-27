#!/usr/bin/env bash
set -o pipefail
clojure -M:test:integration -m cognitect.test-runner -d test -d integration -n ca.jhuo.harness.crash-integration-test -n ca.jhuo.harness.effect-crash-integration-test -n ca.jhuo.harness.effect-http-integration-test -n ca.jhuo.harness.effect-integration-test 2>&1 | tee target/services-platform-tests-final-group-b.log
