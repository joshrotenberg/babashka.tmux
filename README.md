# clj-tmux

[![CI](https://github.com/joshrotenberg/clj-tmux/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/joshrotenberg/clj-tmux/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/joshrotenberg/clj-tmux?sort=semver)](https://github.com/joshrotenberg/clj-tmux/releases)
[![Clojars](https://img.shields.io/clojars/v/io.github.joshrotenberg/clj-tmux.svg)](https://clojars.org/io.github.joshrotenberg/clj-tmux)
[![tmux](https://img.shields.io/badge/tmux-3.5a%20to%203.8-blue)](https://github.com/tmux/tmux)
[![Babashka](https://img.shields.io/badge/Babashka-1.13.231-green)](https://babashka.org)
[![JVM](https://img.shields.io/badge/JVM-21-green)](https://clojure.org)
[![License](https://img.shields.io/badge/license-MIT-lightgrey)](LICENSE)

Drive [tmux](https://github.com/tmux/tmux) from Babashka and JVM Clojure.
Create sessions, windows and panes, send input, capture output, and
manage buffers, options, environment and hooks.

Use the same server map API for one-off subprocess calls or a persistent
[control mode](#control-mode) connection. The library drives tmux without
assuming anything about the programs running in panes.

Experimental. The API is not stable.

## Install

Add the [Clojars release](https://clojars.org/io.github.joshrotenberg/clj-tmux)
to `bb.edn` or `deps.edn`.

<!-- x-release-please-start-version -->
```clojure
{:deps {io.github.joshrotenberg/clj-tmux {:mvn/version "0.1.0"}}}
```
<!-- x-release-please-end -->

To pin a Git revision instead, replace `<sha>` with its full commit SHA.

```clojure
{:deps {io.github.joshrotenberg/clj-tmux
        {:git/url "https://github.com/joshrotenberg/clj-tmux"
         :git/sha "<sha>"}}}
```

Upgrading from `babashka.tmux`? Replace the existing dependency entry.
The [migration guide](doc/migration.md) covers the namespace aliases and the
renamed error keywords. Existing require forms still work.

Requires tmux on `PATH`. The current support target is tmux 3.5a through
3.8. Use `supports-flag?` for features that vary by version. JVM Clojure
uses `babashka/process` and `babashka/fs` from `deps.edn`.

## Quick start

```clojure
(require '[clj-tmux.core :as tmux])

(def srv {:socket-name "demo"})

(def ids (tmux/new-session! srv {:name "work" :width 120 :height 40 :cmd ["bash"]}))
;;=> {:session-id "$0", :window-id "@0", :pane-id "%0"}

(tmux/send-keys! srv (:pane-id ids) "echo hello" {:literal? true})
(tmux/send-keys! srv (:pane-id ids) "Enter")
(tmux/capture-pane srv (:pane-id ids))
;;=> the screen as a string, one line per row

(tmux/kill-server! srv)
```

## Control mode

By default each call runs a `tmux` subprocess. To run many calls or receive
notifications, open one control connection and pass `(control/server conn)`
to the same functions. `with-temp-server` gives a script or test its own
server and stops it afterwards.

```clojure
(require '[clj-tmux.control :as control])

(tmux/with-temp-server [srv]
  (let [{:keys [session-id pane-id]} (tmux/new-session! srv {:cmd ["cat"]})]
    (control/with-connection [conn srv {:session session-id}]
      (tmux/query (control/server conn) pane-id "#{pane_id}"))))
;;=> "%0"
```

## Waiting for output

`clj-tmux.io` watches a pane and delivers text to it. Sources, handlers and
input strategies are functions you can replace.

```clojure
(require '[clj-tmux.io :as io])

(tmux/with-temp-server [srv]
  (let [{:keys [pane-id]} (tmux/new-session! srv {:cmd ["sh"]})
        w (io/watch srv pane-id {:sources  [(io/capture-source)]
                                 :handlers {:build (io/matcher {:done #"(?m)^built$"})}})]
    (try
      (io/send! srv pane-id "sleep 1; echo built" (io/submit (io/paste)))
      (io/await w :build #(get-in % [:matches :done]) {:timeout-ms 5000})
      (finally (io/stop! w)))))
;;=> {:matches {:done "built"}}
```

## Guides

| Guide | Covers |
|---|---|
| [Servers and targets](doc/servers.md) | Server maps, temporary servers, version checks, ids, finding the calling pane |
| [Sessions, windows and panes](doc/layout.md) | Creating, listing and arranging, floating panes, marks, navigation |
| [Input and output](doc/input-output.md) | Keys, capture, paste buffers, client keys, pane watchers |
| [Control mode](doc/control-mode.md) | Persistent connections, notifications, format subscriptions |
| [Server snapshots](doc/snapshots.md) | Reading the whole server, comparing snapshots, lifecycle events |
| [Prompts, menus and popups](doc/terminal-ui.md) | Interacting with a person at an attached terminal |
| [Options, hooks and server jobs](doc/configuration.md) | Options, environment, hooks, key bindings, shell jobs, conditions |
| [Formats and raw commands](doc/formats-and-commands.md) | Literal text, tmux formats, raw commands, batches |
| [Errors](doc/errors.md) | Exception data and every error type |
| [Command inventory](doc/command-inventory.md) | Each tmux command, its wrapper and version differences |

## Errors

Failures throw `ex-info` with a `:type` in the exception data. Object lists
are empty when no server is running.

```clojure
(try (tmux/capture-pane srv "%9")
     (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
;;=> :clj-tmux.core/no-server, or :clj-tmux.core/error when only the pane is missing
```

## Development

```sh
bb lint
script/test bb test
script/test bb jvm-test
```

See the [development notes](doc/development.md), [release guide](doc/releasing.md)
and [changelog](CHANGELOG.md).

## License

MIT
