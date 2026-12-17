# Servers and targets

How to name a server, find out what it supports and refer to the objects in it.
Examples use `tmux` for `clj-tmux.core`.

## Server maps

Commands take a server map as the first argument. Inside a pane, [`locate`](#locating-the-calling-pane)
can discover the server for you.

| Key | Meaning |
|---|---|
| `:socket-name` | `tmux -L name` |
| `:socket-path` | `tmux -S path` |
| `:config` | `tmux -f file`. Defaults to `/dev/null` when a socket is given, so the user's configuration and plugins are not loaded. `:config nil` loads the default file. |
| `:timeout-ms` | Positive integer limiting the wait for a command response. Defaults to 30 seconds over control mode and no limit for subprocesses. |
| `:tmux` | the tmux binary, default `"tmux"` |
| `:env`, `:extra-env` | environment of the tmux process (replace, add); a server started by the call inherits it |

`{}` is the default server, with no socket or config arguments.

```clojure
(tmux/start-server! srv)       ; and keep it up with no sessions
(tmux/server-running? srv)     ;=> true
(tmux/server-info srv)         ;=> {:pid 6491, :start-time 1797012782, :version "3.8", :socket-path "..."}
(tmux/kill-server! srv)        ;=> true, and removes the socket file
```

Socket paths longer than the OS limit (about 104 bytes on macOS) fail before
tmux runs.

## Temporary servers and control connections

Use `with-temp-server` for a script or test that needs an isolated server.
The scope starts an empty server and returns the value of its last
expression. Here the inner scope closes its control client first, then
the outer scope stops the server and all its sessions.

```clojure
(require '[clj-tmux.core :as tmux]
         '[clj-tmux.control :as control])

(tmux/with-temp-server [srv]
  (let [{:keys [session-id pane-id]} (tmux/new-session! srv {:cmd ["cat"]})]
    (control/with-connection [conn srv {:session session-id}]
      (tmux/query (control/server conn) pane-id "#{pane_id}"))))
;;=> "%0"
```

- Each temporary server gets a private directory under `/tmp` and an
  explicit `/dev/null` config. To choose a trusted config or binary, use
  `[srv {:config "/path/to/tmux.conf" :tmux "/path/to/tmux"}]`. The scope
  rejects caller-supplied socket paths, socket names and connections.
- The scope owns the foreground `tmux -D` process. Cleanup stops that
  process directly. A temporary hard link keeps the original socket's
  inode reserved. If the body starts a replacement server at the same
  path, cleanup leaves it running and reachable. The caller owns that
  replacement and any unrelated files left in the directory.
- `control/with-connection` also works on an existing server. It accepts
  `[conn srv]` or `[conn srv opts]` with the options of `control/connect`.
  It closes only the client it opens. Early disconnects and repeated
  `control/close!` calls are safe.
- Both scopes unwind on exceptions. If cleanup also fails, the original
  exception carries the cleanup error in `.getSuppressed`. Finish any
  work that needs the server or connection before leaving its scope.

## Discovering capabilities

The [command inventory](command-inventory.md) maps tmux commands to public functions,
lists the flags they use and identifies commands available through the raw
API. It also covers differences between the three tested releases.

Use the command list reported by tmux to check for version-specific features.
For example, `capture-pane -M` is available in 3.7c and absent in 3.5a.

```clojure
(tmux/list-commands srv)                    ; maps with :name, :alias and :usage
(tmux/supports-command? srv "list-panes")   ; aliases like "lsp" also work
(tmux/supports-flag? srv :capture-pane "-M")
```

## Targets and ids

Functions that create objects return their ids: `$` sessions, `@` windows,
`%` panes. Prefer them to names and indexes. Any tmux target string works.
`exact` builds `=name`, which matches a name exactly instead of by prefix:

```clojure
(tmux/has-session? srv (tmux/exact "work"))
```

`has-session?` returns `false` when tmux reports no running server or
no matching session. Other failures, including socket permission errors,
throw. If a lookup fails, keep any saved session state until you can
check again.

tmux reuses pane ids after a server restart, and a respawned pane keeps
its id while running a new process. `pane-identity` adds the pid of the
pane's process and the server's pid and start time, and `same-pane?`
checks them:

```clojure
(def id (tmux/pane-identity srv "%0"))
;;=> {:pane-id "%0", :pane-pid 7012, :server-pid 6491, :server-start-time 1797012782}
(tmux/same-pane? srv id)
;;=> false once the process exits or is replaced, or the server restarts
```

The process is the one tmux started in the pane. Programs launched from a
shell in the pane don't change the identity.

Look up one object with the same `:fields` and `:extra` options as the list
functions. A missing object returns `nil`. A bare number passed to `window`
is a window index. Use a qualified target to specify the session.

```clojure
(tmux/session srv (tmux/exact "work") {:fields [:id :name :attached]})
(tmux/window srv "work:0" {:fields [:id :name] :extra {:pane "#{pane_id}"}})
(tmux/pane srv "%0" {:fields [:id :current-path]})
```

## Locating the calling pane

Inside a tmux pane, `locate` reads `TMUX` and `TMUX_PANE` from the process
environment. The returned `:server` includes the socket path and server
identity. You can pass it directly to other commands.

```clojure
(let [{:keys [server pane-id window-id session-id links]} (tmux/locate)]
  {:pane pane-id
   :cwd (tmux/query server pane-id "#{pane_current_path}")
   :window window-id
   :session session-id
   :positions (keys links)})

;; A tool can supply just the two values it received from a pane.
(tmux/locate {"TMUX" "/tmp/work,team.sock,1234,0" "TMUX_PANE" "%2"})
```

The socket path can contain commas. The last two fields of `TMUX` are the
server PID and the session number at launch. `:launch-session-id` records
that original session when available. The current `:window-id` and `:links`
come from a fresh [snapshot](snapshots.md), so they follow pane and
window moves. Each link is keyed by `[session-id index]`. If several sessions
share the window, `:session-id` is `nil` and all links remain available.

`:pane-active?` describes focus within the window. Each link's `:active?`
describes focus within its session. Neither identifies a particular viewing
client. Use the snapshot's `:attachments` for that. A pane retained with
`remain-on-exit` still has a location and reports `:dead? true`.

`locate` only queries the supplied socket and looks up the exact pane ID.
These failures throw `ex-info` with a distinct `:type`.

| Type | Meaning |
|---|---|
| `:clj-tmux.core/missing-env` | A required variable is absent. See `:variable`. |
| `:clj-tmux.core/invalid-env` | A variable has an invalid value. See `:variable`. |
| `:clj-tmux.core/no-server` | No server is listening at the recorded socket. |
| `:clj-tmux.core/server-changed` | The server PID differs from the one in `TMUX`. |
| `:clj-tmux.core/pane-not-found` | The original server is running but the pane is gone. |

The PID check catches restarts that reuse pane IDs. `TMUX` contains no
server start time, so an old environment cannot reveal reuse of both the
server PID and the pane ID. For later checks, save a `pane-identity` too.
