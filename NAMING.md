# Migrating to clj-tmux

The project is now [joshrotenberg/clj-tmux](https://github.com/joshrotenberg/clj-tmux).
The same library runs on Babashka and JVM Clojure. The public API uses a
project-specific prefix to reduce the chance of a classpath collision
with another library that supplies `tmux/core.clj`.

## Update the Git dependency

In `bb.edn` or `deps.edn`, replace the old dependency with the
[installation example](README.md#install). Use a commit containing the
new namespaces. Keep one entry for the library in the dependency graph.

| Setting | Previous | Current |
| --- | --- | --- |
| Git dependency key | `io.github.joshrotenberg/babashka.tmux` | `io.github.joshrotenberg/clj-tmux` |
| Git URL | `https://github.com/joshrotenberg/babashka.tmux` | `https://github.com/joshrotenberg/clj-tmux` |

GitHub redirects the old URL. Existing pinned revisions keep their original
namespaces. To update a local clone, run

```sh
git remote set-url origin https://github.com/joshrotenberg/clj-tmux.git
```

## Update require forms at your own pace

| API | Existing namespace | New namespace | Suggested alias |
| --- | --- | --- | --- |
| Driver and server maps | `babashka.tmux` | `clj-tmux.core` | `tmux` |
| Control connections | `babashka.tmux.control` | `clj-tmux.control` | `control` |
| Pane input and output | `babashka.tmux.io` | `clj-tmux.io` | `io` |
| Lifecycle watchers | `babashka.tmux.lifecycle` | `clj-tmux.lifecycle` | `life` |

```clojure
(require '[clj-tmux.core :as tmux]
         '[clj-tmux.control :as control]
         '[clj-tmux.io :as io]
         '[clj-tmux.lifecycle :as life])
```

Keep your existing aliases to leave calls such as `tmux/list-panes`
unchanged. The four original namespaces still work, including the scope
macros. They share the same implementation and can use the same server
maps, connections and watchers. No removal date is scheduled. Removing
these entry points would require an announced breaking release.

**Keep error keywords unchanged.** For example, if you switch the
`control` alias to `clj-tmux.control`, replace `::control/closed` with
`:babashka.tmux.control/closed`. Auto-resolved keywords change when
their alias changes. The library still returns the original literal
keywords so existing error handlers keep working.

The implementation files live under `src/clj_tmux/`. The `impl`
namespaces, internal records and test helpers are private. Code that
redefines a Var for testing should target its definition in the new
namespace. The original Vars hold references to the same functions.

To roll back, restore the old require forms and pin the last revision
before the namespace migration,
[`998be821fc14619202fc72088d422371b884edd9`](https://github.com/joshrotenberg/clj-tmux/commit/998be821fc14619202fc72088d422371b884edd9).
The new Git URL works with that revision too.

## Verify a downstream consumer

Run these commands from the checkout root with tmux on `PATH` and Java
installed. The consumer uses `:local/root` and its own dependency file.

```sh
cd test/consumer
bb --config deps.edn smoke.clj
bb clojure -M smoke.clj
```

The consumer mixes all four namespace pairs on one private server,
sends input over control mode, checks a lifecycle snapshot and verifies
the closed-connection error. CI runs it on both runtimes with tmux 3.8.
To check a Git revision from outside the checkout, copy `smoke.clj` to
an empty directory, use the [Git dependency](README.md#install) in
`deps.edn` there and run the same two commands.

## Name checks on 2026-12-14

- [GitHub repository search](https://github.com/search?q=clj-tmux+in%3Aname&type=repositories)
  returned `shadow-cljs-tmux` projects and no exact `clj-tmux` match.
  Searches for Clojure namespace declarations for the six candidate names
  above found no exact match. Related code includes
  [`libtmux.core`](https://github.com/libtmux/libtmux-java/blob/ac70752fbb8728c8b5c3ddcb2f4660279e4c59db/libtmux-clojure/src/main/clojure/libtmux/core.clj)
  and [`libtmux.control`](https://github.com/libtmux/libtmux-java/blob/ac70752fbb8728c8b5c3ddcb2f4660279e4c59db/libtmux-clojure/src/main/clojure/libtmux/control.clj).
- [Clojars](https://clojars.org/search?q=tmux) lists `io.github.hive-agi/hive-tmux`
  and `speclj-tmux`. Searches for `clj-tmux` on [Clojars](https://clojars.org/search?q=clj-tmux)
  and [Maven Central](https://search.maven.org/solrsearch/select?q=a%3A%22clj-tmux%22&wt=json)
  returned no matches. Neither registry returned metadata for the proposed
  `io.github.joshrotenberg/clj-tmux` coordinate.

These searches cover indexed public results only. The installation
example uses a Git dependency. No registry publication is required.
