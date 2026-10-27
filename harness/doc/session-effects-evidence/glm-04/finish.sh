#!/usr/bin/env bash
set -euo pipefail

clojure -M:live -m ca.jhuo.harness.session-effects-live sessions target/session-effects-live/glm-04 2>&1 | tee target/session-effects-live-sessions-04.log
clojure -M:live -m ca.jhuo.harness.session-effects-live reuse target/session-effects-live/glm-04 2>&1 | tee target/session-effects-live-reuse-04.log
clojure -M:live -m ca.jhuo.harness.session-effects-live grade target/session-effects-live/glm-04 2>&1 | tee target/session-effects-live-grade-04.log
clojure -M:live -m ca.jhuo.harness.session-effects-live export target/session-effects-live/glm-04 doc/session-effects-evidence/glm-04 2>&1 | tee target/session-effects-live-export-04.log
clojure -M:live target/session-effects-audit.clj target/session-effects-live/glm-04 doc/session-effects-evidence/glm-04 2>&1 | tee target/session-effects-live-audit-04.log
clojure -M:live target/session-effects-facts-summary.clj doc/session-effects-evidence/glm-04 2>&1 | tee target/session-effects-live-summary-04.log
