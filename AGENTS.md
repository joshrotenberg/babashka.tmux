# Working on clj-tmux

Keep the driver independent of the programs running inside panes. The
same source must load in Babashka and JVM Clojure. Keep build and test
dependencies out of the runtime classpath.

- Public APIs live under `src/clj_tmux`. Preserve the compatibility
  namespaces under `src/babashka` and the error keywords in the
  [migration guide](doc/migration.md).
- Update the [command inventory](doc/command-inventory.md) and its coverage
  test when command support changes. Document public behavior in the guide
  for its topic under `doc/`. Keep the README to the essentials.
- Use private tmux sockets for tests. Run `script/test bb test`,
  `script/test bb jvm-test` and `bb lint`. Cover both subprocess and
  control mode when changing command behavior.
- For dependency, namespace or build changes, run `bb jar` then `bb smoke`.
  The consumer test should work without the checkout on the classpath.
- Use conventional commit subjects for squash merges so release-please
  can prepare the changelog. See the
  [release guide](doc/releasing.md).
