# Changelog

## 0.1.0 (2026-12-17)

First release of clj-tmux for Babashka and JVM Clojure. The API is experimental.
Tested with tmux 3.5a, 3.7c and 3.8 on Linux and Homebrew tmux on macOS.

### Driver

- Create and manage sessions, windows, panes and clients. Configure options, environment variables and hooks. Use the [command inventory](https://github.com/joshrotenberg/clj-tmux/blob/v0.1.0/doc/command-inventory.md) to find wrappers or call tmux directly. (#1, #20)
- Use one-off commands or a persistent control connection with concurrent requests, notifications and command batches. (#4, #20)
- Send literal or multiline text, verify delivery before submitting, capture scrollback and watch pane output. (#3, #20)
- Inspect a server snapshot, locate the calling pane, track lifecycle changes and run isolated temporary servers. (#20)
- Lint the scope macros with the clj-kondo configuration included in the jar. (#29)

### Upgrading from Git revisions

- Replace the old dependency with `io.github.joshrotenberg/clj-tmux`. Use `clj-tmux.core`, `clj-tmux.control`, `clj-tmux.io` and `clj-tmux.lifecycle`. The original `babashka.tmux` namespaces remain available. See the [migration guide](https://github.com/joshrotenberg/clj-tmux/blob/v0.1.0/doc/migration.md). (#21)
- Control replies preserve carriage returns. (#22)
- `has-session?` now propagates connection errors. It returns false when tmux reports a missing session or no server. (#27)
- `pane-identity` now includes the pane's process ID. `same-pane?` returns false after that process exits or is replaced. Save identities again after upgrading, since older ones no longer match. (#28)
- Argument errors that had no `:type` now use `:clj-tmux.core/invalid-argument`. (#29)
- Error `:type` keywords now use the `clj-tmux` namespaces, even when you call through `babashka.tmux`. In error handlers, replace `:babashka.tmux/...` with `:clj-tmux.core/...`. The migration guide lists the other prefixes. (#31)
