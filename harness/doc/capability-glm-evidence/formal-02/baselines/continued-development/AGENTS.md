Use ./bin/clj for the prepared offline Java classpath. Run ./bin/clj verify.clj for the unit suite.
Invoke the CLI with ./bin/clj -m ca.jhuo.harness.cli ARGS. Work from the project root.
Keep existing tests, project rules, launchers, dependencies and the Cordure kernel unchanged.
Add regressions in new *_test.clj files under harness/test. Integration services are not available inside project commands.
