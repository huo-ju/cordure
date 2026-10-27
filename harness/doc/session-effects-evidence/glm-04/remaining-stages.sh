#!/usr/bin/env bash
set -euo pipefail

# Build and reuse reported failed acceptance (exit 2). Preserve those results
# and run the remaining independent checks against the same frozen store.
grade_exit=0
clojure -M:live -m ca.jhuo.harness.session-effects-live grade target/session-effects-live/glm-04 2>&1 | tee target/session-effects-live-grade-04.log || grade_exit=$?
if [[ "$grade_exit" != 0 && "$grade_exit" != 2 ]]; then
  exit "$grade_exit"
fi
printf '{"grade":%d}\n' "$grade_exit" > target/session-effects-live-grade-exit-04.json
clojure -M:live -m ca.jhuo.harness.session-effects-live export target/session-effects-live/glm-04 doc/session-effects-evidence/glm-04 2>&1 | tee target/session-effects-live-export-04.log
clojure -M:live target/session-effects-audit.clj target/session-effects-live/glm-04 doc/session-effects-evidence/glm-04 2>&1 | tee target/session-effects-live-audit-04.log
clojure -M:live target/session-effects-facts-summary.clj doc/session-effects-evidence/glm-04 2>&1 | tee target/session-effects-live-summary-04.log
