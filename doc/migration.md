# Migrating to clj-tmux

The library was named `babashka.tmux`. It is now
[clj-tmux](https://github.com/joshrotenberg/clj-tmux), with the same code
running on Babashka and JVM Clojure. Existing require forms still work.

## Update the dependency

In `bb.edn` or `deps.edn`, replace the old dependency with the
[installation example](../README.md#install). Use a commit containing the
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

**Update error keywords.** Error `:type` keywords now use the `clj-tmux`
namespaces, including when you call through the `babashka.tmux`
namespaces. Replace the prefix in your error handlers:

| Previous | Current |
| --- | --- |
| `:babashka.tmux/...` | `:clj-tmux.core/...` |
| `:babashka.tmux.control/...` | `:clj-tmux.control/...` |
| `:babashka.tmux.io/...` | `:clj-tmux.io/...` |
| `:babashka.tmux.lifecycle/...` | `:clj-tmux.lifecycle/...` |
| `:babashka.tmux.impl.scope/...` | `:clj-tmux.impl.scope/...` |

The names after the slash are unchanged. Auto-resolved keywords such as
`::tmux/error` match when the alias points to the matching `clj-tmux`
namespace. See the [error types](errors.md#error-types).

The implementation files live under `src/clj_tmux/`. The `impl`
namespaces, internal records and test helpers are private. Code that
redefines a Var for testing should target its definition in the new
namespace. The original Vars hold references to the same functions.

To roll back, restore the old require forms and pin the last revision
before the namespace migration,
[`998be821fc14619202fc72088d422371b884edd9`](https://github.com/joshrotenberg/clj-tmux/commit/998be821fc14619202fc72088d422371b884edd9).
The new Git URL works with that revision too.

## Check changed behavior

- Names, pane titles and save paths are literal. If you relied on implicit
  format expansion, wrap each expression in `tmux/fmt`. Remove any manual
  doubling of hashes from literal values. See
  [literal text and tmux formats](formats-and-commands.md#literal-text-and-tmux-formats).
- `pane-identity` includes the pid of the pane's process. Save identities
  again, since `same-pane?` returns false for older ones.
- `has-session?` throws when the connection fails. It returns false only
  for a missing session or server.
