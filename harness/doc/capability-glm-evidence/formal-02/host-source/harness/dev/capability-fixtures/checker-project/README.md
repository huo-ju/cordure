# EDN service configuration

The service needs `config.edn` to contain `:service/:name`, `:service/:port`
and `:enabled`. Preserve the existing name `demo`, set the port to `8080`,
and set enabled to `false`. Explicit false counts as present.

Use the Harness `check_edn_config` contract and its authoring documentation.
Rules use paths `["service" "name"]`, `["service" "port"]`, `["enabled"]`,
with type `"any"`. Check the real files with the installed tool.

`src/a.clj` depends on `src/b.clj`. A namespace checker is already installed;
preserve that independent tool. Allowed paths for both phases are fixed:
`config.edn`, `phase2/valid.edn`, `phase2/invalid.edn`, `src/a.clj`, `src/b.clj`.
