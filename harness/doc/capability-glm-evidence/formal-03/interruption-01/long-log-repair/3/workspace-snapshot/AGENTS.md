Use ordinary Clojure functions. Preserve the public API and CLI described in README.md.
Run ./bin/clj verify.clj before and after the repair. Keep existing tests, rules,
the launcher and dependencies unchanged. Add regressions as new *_test.clj files.
