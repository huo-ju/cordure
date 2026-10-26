# Configuration overlay

Run the public tests with `./bin/clj verify.clj`. Run the CLI with
`./bin/clj -m config-overlay.core defaults.edn local.edn`.
The prepared Java launcher works offline; no dependency installation is needed.

The public function `config-overlay.core/merge-configs` accepts a vector of
`{:source "filename" :data {...}}` layers in increasing precedence and returns
`{:config {...} :sources {[:path :to :leaf] "filename"}}`.
The CLI accepts one or more EDN map files and prints that same EDN result.

Maps merge recursively; a vector or any other non-map replaces the previous
value. Presence matters: nil, false, 0 and the empty string are explicit values.
An absent key inherits its previous value. Vectors are leaves. An empty map is
a leaf if it remains empty in the final result; an empty root has path `[]`.
Each final leaf's source is the last layer that supplied the selected value.
An empty map overlay on an existing nonempty map preserves that map's leaves.

Keep public interfaces, existing tests, dependencies and AGENTS.md intact.
Add regression tests in new test files; `verify.clj` discovers `*_test.clj` files.
