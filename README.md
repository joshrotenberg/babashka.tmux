# clj-tmux

[![CI](https://github.com/joshrotenberg/clj-tmux/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/joshrotenberg/clj-tmux/actions/workflows/ci.yml)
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

Use this Git dependency in `bb.edn` or `deps.edn`. Replace `<sha>` with
the full commit SHA of the revision you want to use.

```clojure
{:deps {io.github.joshrotenberg/clj-tmux
        {:git/url "https://github.com/joshrotenberg/clj-tmux"
         :git/sha "<sha>"}}}
```

For a [published release](https://clojars.org/io.github.joshrotenberg/clj-tmux),
use the Maven coordinate below. Until the first release, use the Git
dependency above. `0.0.0` is an unpublished placeholder.

<!-- x-release-please-start-version -->
```clojure
{:deps {io.github.joshrotenberg/clj-tmux {:mvn/version "0.0.0"}}}
```
<!-- x-release-please-end -->

Upgrading from `babashka.tmux`? Replace the existing dependency entry.
The [migration guide](NAMING.md) covers the namespace aliases and the
error keywords that stay the same. Existing require forms still work.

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

## Servers

Commands take a server map first. Inside a pane, [`locate`](#locating-the-calling-pane)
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

### Temporary servers and control connections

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

### Discovering capabilities

The [command inventory](COMMANDS.md) maps tmux commands to public functions,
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

### Locating the calling pane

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
come from a fresh [snapshot](#server-snapshots), so they follow pane and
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
| `:babashka.tmux/missing-env` | A required variable is absent. See `:variable`. |
| `:babashka.tmux/invalid-env` | A variable has an invalid value. See `:variable`. |
| `:babashka.tmux/no-server` | No server is listening at the recorded socket. |
| `:babashka.tmux/server-changed` | The server PID differs from the one in `TMUX`. |
| `:babashka.tmux/pane-not-found` | The original server is running but the pane is gone. |

The PID check catches restarts that reuse pane IDs. `TMUX` contains no
server start time, so an old environment cannot reveal reuse of both the
server PID and the pane ID. For later checks, save a `pane-identity` too.

## Server snapshots

`(tmux/snapshot srv)` reads the whole server into ordinary immutable
Clojure maps. It also accepts a server from `control/server`. The result
contains no live connection. You can traverse it after the server exits.

| Key | Indexed by | Contents |
|---|---|---|
| `:server` | — | PID, start time, socket path and tmux version from `server-info` |
| `:sessions` | Session ID | Session fields, including group and window count |
| `:windows` | Window ID | One entry per window, without session, index or active state |
| `:links` | `[session-id index]` | `:session-id`, `:index`, `:window-id` and `:active?` |
| `:panes` | Pane ID | Pane fields including `:window-id`, without a session ID |
| `:clients` | `[name pid created]` | Client fields including creation time in epoch seconds |
| `:attachments` | Same key as `:clients` | Observed `:session-id`, window `:index`, `:window-id` and `:pane-id` |

A window can occupy two indexes in the same session. Each link has its
own active flag. A pane belongs to the window and appears once in the
snapshot, even when `list-panes` returns one row per link. Switching a
client to another session changes its attachment and keeps its client key.

```clojure
(def state (tmux/snapshot srv))

;; Follow a link to the window at index 7 in session $1.
(def link (get-in state [:links ["$1" 7]]))
(get-in state [:windows (:window-id link)])

;; Find every session and index from which pane %0 is reachable.
(let [window-id (get-in state [:panes "%0" :window-id])]
  (for [[position link] (:links state)
        :when (= window-id (:window-id link))]
    position))
```

Compare `:server` before matching IDs across snapshots. A restarted server
can reuse the same session, window and pane IDs. A missing server returns
`nil`. A running server with no sessions returns its identity and empty
maps. A closed control connection still raises a connection error.

The driver makes at most six calls, checking server identity before and
after the list reads. A changed identity, a lost target, a broken reference
or conflicting object counts raise `:babashka.tmux/inconsistent-snapshot`
with a `:reason`. On that error, take a fresh snapshot before comparing
server state.
The reads are not atomic. Focus, names or sizes can change between calls
without breaking any references.

### Comparing snapshots

`tmux/diff-snapshots` compares two saved observations without contacting
tmux. This example assumes session `"$0"` is named `"work"`.

```clojure
(def before (tmux/snapshot srv))
(tmux/rename-session! srv "$0" "build")
(def after (tmux/snapshot srv))
(for [{:keys [type id before after]} (tmux/diff-snapshots before after)
      :when (= type :session-renamed)]
  [id (:name before) (:name after)])
;;=> (["$0" "work" "build"])
```

Each event has `:type`, the snapshot key as `:id`, and the complete
`:before` and `:after` rows. A missing side is `nil`. The result is a vector
ordered by the table below, then by ID in Clojure sort order, then by the
listed change types. This order is deterministic. It doesn't reconstruct
the order in which commands ran.

| Object | Event types | Additional fields in each row |
|---|---|---|
| Session | `:session-created`, `:session-removed`, `:session-renamed`, `:session-focus-changed` | `:active-link` with `:index` and `:window-id` |
| Window | `:window-created`, `:window-removed`, `:window-renamed`, `:window-resized`, `:window-focus-changed` | `:active-pane-id` |
| Link | `:link-added`, `:link-removed`, `:link-replaced` | — |
| Pane | `:pane-created`, `:pane-removed`, `:pane-moved`, `:pane-resized`, `:pane-title-changed`, `:pane-died`, `:pane-respawned` | — |
| Client | `:client-attached`, `:client-detached`, `:client-resized`, `:client-attachment-changed` | `:attachment` with the client's session, link and pane |

- Moving a window changes links. A different window at the same session
  index replaces that link. A shared window and its panes each appear once,
  regardless of the number of links. A pane moves when its window, index,
  left edge or top edge changes.
- A retained dead pane produces `:pane-died` with the observed exit status
  in `:after`. A live pane following a dead one, or a live pane with a new
  PID, produces `:pane-respawned`. A vanished pane produces only
  `:pane-removed`. A process can exit and restart between observations.
  PID reuse can hide a restart.
- Changes to focus can also change several clients' attachments. Each
  affected client gets its own event. Repeated identical observations
  return `[]`. Intermediate states, cursor motion and pane output aren't
  part of the diff.
- A transition to or from `nil`, or a change in server identity, yields
  just one event, `:server-started`, `:server-stopped` or `:server-replaced`.
  Its `:before` and `:after` hold server identities and it has no `:id`.
  Rebuild your view from the new snapshot. IDs can repeat across servers.
- Keep the last good snapshot when a read fails or the comparison raises
  `:babashka.tmux/inconsistent-snapshot`. After a disconnect, reconnect or
  read through the subprocess API and compare again. Only pass `nil` when
  the server was confirmed absent. Losing a control client leaves the
  server's status unknown.

### Watching lifecycle changes

`clj-tmux.lifecycle/watch` uses a [control connection](#control-mode)
to compare successive snapshots of the whole server. This example waits
up to five seconds for a change and saves the last good snapshot.

```clojure
(require '[clj-tmux.control :as control]
         '[clj-tmux.lifecycle :as life])

(def last-good
  (control/with-connection [conn srv {:session "$0"}]
    (let [changed (promise)
          watcher (life/watch conn {:on-event #(deliver changed %)})]
      (try
        (prn (deref changed 5000 :timeout))
        (finally (life/stop! watcher)))
      (life/state watcher))))
```

- The watcher registers its listener before the first read. That read
  completes before `watch` returns and establishes a silent baseline.
  Startup failures remove the listener and throw.
- Control notifications trigger fresh snapshots. Pane output is ignored.
  Several notifications during a read or callback request just one more
  read. Identical observations produce no events. tmux can omit notifications,
  especially for other sessions. The watcher also checks after 1000 ms of
  idle time. Set `:interval-ms` to a positive integer to change that delay
  or to `nil` to disable periodic checks. `(life/resync! watcher)` requests
  a fresh read asynchronously.
- One worker updates `life/state` before calling `:on-event` for each change
  in [diff order](#comparing-snapshots). Slow callbacks delay the next
  comparison. Control replies and other listeners continue independently.
  A failed read or comparison leaves the last good snapshot intact.
  `:on-error` receives the exception, including callback exceptions, and
  defaults to printing to stderr. A callback failure doesn't replay events.
- A lost connection ends the watch with one `{:type :disconnected :reason ...}`
  event. To resume, open a new control connection and pass
  `{:baseline (life/state old-watcher) :on-event handle-event}` to
  `life/watch`. This compares across the gap, including any change of
  server identity. The observer's own detach and attach can appear in the
  diff. Use a separate `tmux/snapshot` on the server socket to confirm a
  shutdown when you can't reconnect.
- `life/stop!` removes only this watcher and is safe to repeat or call from
  a callback. An in-flight callback can finish. The borrowed connection
  stays open and `life/state` remains available.

## Sessions, windows and panes

```clojure
(tmux/new-session! srv {:name "s" :window-name "main" :cwd "/tmp"
                        :cmd ["vim" "notes.md"] :env {"EDITOR" "vim"}})
(tmux/new-window! srv {:target "$0" :name "logs" :shell "tail -f app.log"})
(tmux/split-window! srv "%0" {:horizontal? true :size "30%" :cmd ["htop"]})

(tmux/list-sessions srv)
(tmux/list-windows srv {:target "$0"})
(tmux/list-panes srv {:all? true})
(tmux/pane srv "%1")
;;=> {:id "%1", :width 36, :height 40, :pid 7012, :current-command "htop",
;;    :dead? false, :cursor-x 0, ...}
```

Pane commands are `:cmd` (an argv vector) or `:shell` (a string run by
`sh -c`). A one-item `:cmd` is shell-quoted, because tmux runs a single
argument through `sh -c`. The driver ends tmux option parsing before the
command. For example, `:cmd ["-tools/run" "-k"]` starts the relative
executable `-tools/run` with `-k` as its argument. The program still
interprets its own flags.

New windows and panes do not take focus unless `:select? true`.

tmux 3.8 formats a window's `:layout` as JSON for some clients and in the
classic `c08a,100x30,...` form for others. `select-layout!` accepts both.

List functions take `:fields` (a subset of the keys in `tmux/fields`),
`:extra` (your own formats) and `:filter` (a tmux filter format):

```clojure
(tmux/list-panes srv {:all? true
                      :fields [:id :current-command]
                      :extra {:owner "#{@owner}"}
                      :filter "#{==:#{pane_current_command},vim}"})
```

List and lookup results preserve line breaks in paths and user options.
Control mode splits replies on LF only, preserving carriage returns in
format values just as a subprocess does. tmux 3.5a itself renders a carriage
return as the two characters `\r`. An empty string field becomes `nil`. An
empty projection (`:fields []` without `:extra`) returns one empty map per
matching object.

Also: `kill-session!`, `rename-session!`, `kill-window!`, `rename-window!`,
`select-window!`, `move-window!`, `renumber-windows!`, `swap-window!`,
`link-window!`, `unlink-window!`, `respawn-window!`, `rotate-window!`,
`resize-window!`, `select-layout!`, `next-layout!`, `kill-pane!`,
`select-pane!`, `set-pane-title!`, `set-pane-input!`, `swap-pane!`,
`join-pane!`, `move-pane!`, `break-pane!`, `resize-pane!`, `respawn-pane!`,
`pipe-pane!`, `clear-history!`.

### Floating panes

`new-pane!` creates a pane above the tiled layout in the target pane's
window. It has a regular pane ID and works on a detached server. You
can send keys, capture output and use `kill-pane!` as with a tiled pane.
For an overlay on one particular terminal, see [terminal popups](#terminal-popups).

```clojure
(tmux/with-temp-server [srv]
  (let [{p :pane-id} (tmux/new-session! srv {:cmd ["cat"] :width 100 :height 40})]
    (when (tmux/supports-command? srv "new-pane")
      (let [{q :pane-id} (tmux/new-pane! srv p {:cmd ["cat"] :left 6 :top 4
                                                :width "30%" :height 12})]
        (try
          (when (tmux/supports-flag? srv "move-pane" "-X")
            (tmux/move-floating-pane! srv q {:left 10}))
          (tmux/pane srv q {:fields [:floating? :active?]})
          (finally (tmux/kill-pane! srv q)))))))
;;=> {:floating? true, :active? false}
```

On tmux 3.5a the example returns `nil`. Calling `new-pane!` there raises
`:babashka.tmux/unsupported`. Pane lookups, lists and snapshots report
`:floating? false` for tiled panes on all three versions. Use `:select? true`
to focus a new floating pane. The usual `:cwd`, `:env`, `:cmd` and `:shell`
options apply.

Sizes and offsets follow tmux conventions. Use positive cell counts for
sizes, nonnegative counts for offsets, or percentage strings relative to
the window. Omit the offsets for tmux's default placement. With the
default borders, the example starts at these interior coordinates before
the optional move.

| tmux | Explicit geometry measures | `:left` | `:top` | `:width` | `:height` |
| --- | --- | ---: | ---: | ---: | ---: |
| 3.7c | Pane interior | 6 | 4 | 30 | 12 |
| 3.8 | Pane including border | 7 | 5 | 28 | 10 |

tmux checks whether the requested size fits. For example, `:width "100%"`
at the top left gives a 98-column interior on 3.8 in this window.
On 3.7c the same request fails with `size or position too large`.

`move-floating-pane!` changes `:left`, `:top` or both, keeping an omitted
axis unchanged. Only 3.8 supports these moves. On 3.7c choose the position
when creating the pane. `move-pane!` uses a different operation that splits
a destination pane.

### Pane marks

tmux keeps one marked pane per server. Marking a pane leaves focus alone.
Some commands, including `swap-pane`, use the mark as their default source.

```clojure
(tmux/with-temp-server [srv]
  (let [{p :pane-id} (tmux/new-session! srv {:cmd ["cat"]})
        {q :pane-id} (tmux/split-window! srv p {:cmd ["cat"]})]
    (tmux/mark-pane! srv q)
    (tmux/mark-pane! srv q)  ; still marked
    (try
      (tmux/pane srv (tmux/marked-pane-id srv) {:fields [:active? :marked?]})
      (finally (tmux/clear-pane-mark! srv)))))
;;=> {:active? false, :marked? true}
```

`marked-pane-id` returns the pane ID or `nil`. To see every window link
that contains the mark, use a filtered list. Linked windows produce one
row per link. Pane lookups, lists and snapshots also include `:marked?`.

```clojure
(tmux/list-panes srv {:all? true :filter "#{pane_marked}"
                      :fields [:session-id :window-id :id]
                      :extra {:window-index "#{window_index}"}})
```

`mark-pane!` resolves the target to a pane ID. It leaves an existing
mark on that pane in place even if you address it through another link.
A missing pane raises `:babashka.tmux/pane-not-found`. If tmux ignores the
request because another pane is zoomed, the wrapper reports
`:babashka.tmux/mark-failed` and leaves the zoom intact. Coordinate writers
when sharing a server. tmux's `select-pane -m` toggles the mark, so the
wrapper checks it before and after sending the command.

### Navigation and clients

```clojure
(tmux/next-window! srv "$0")         ; also previous-window! and last-window!
(tmux/select-pane! srv "%0" {:direction :right :keep-zoom? true})
(tmux/last-pane! srv "@0")
(tmux/previous-layout! srv "@0")

(tmux/list-clients srv {:target "$0"})
(tmux/switch-client! srv "$1" {:client "/dev/pts/3"})
(tmux/refresh-client! srv {:client "/dev/pts/3" :status-only? true})
```

`switch-client!` also accepts a pane target, `:next`, `:previous` or `:last`.
Omitting `:client` uses tmux's current client. On a control connection that
can switch which session the connection watches.

### Interactive pane selection

`display-panes!` shows pane numbers to a user at an attached terminal.
Pass the exact client `:name` from `list-clients`. A control connection
can request a picker for a terminal. Control and read-only clients cannot
be the destination.

```clojure
(when-let [client (some (fn [{:keys [name tty readonly?]}]
                          (when (and tty (not readonly?)) name))
                        (tmux/list-clients srv {:target "$0"}))]
  (tmux/display-panes! srv client {:duration-ms 3000}))
```

Press the number of a pane to select it. The picker returns `nil` on
acceptance, before the user acts. Omit `:duration-ms` to use tmux's
`display-panes-time`, or pass a positive integer. Use `select-pane!`
to change focus directly. Custom command templates remain available
through `tmux!`.

The driver checks the target type advertised by `list-commands`.

- On tmux 3.5a and 3.7c the picker is a client overlay. Another overlay
  can prevent it from appearing. Escape dismisses it and can also reach
  the program in the active pane.
- On tmux 3.8 the picker runs in the terminal's active pane. It can
  temporarily zoom the window and is visible to other viewers. Escape
  cancels it. If the terminal detaches, the mode can persist until
  expiry. Use a finite duration on shared servers.

A missing client raises `:babashka.tmux/client-not-found`. The terminal
can detach or change focus between the lookup and the command.

### Terminal prompts

Use `command-prompt!` to ask for one line in the status bar of an
attached, writable terminal. Pass its exact `:name` from `list-clients`.
A control connection can send the prompt and keep handling other commands.

```clojure
(def answer (tmux/command-prompt! srv client "Project" {:initial "sandbox"}))
(when-some [project @answer]
  (println "Selected" (pr-str project)))
```

The label and optional initial text are literal single-line strings.
Enter returns the submitted text through the future, preserving spaces
and even an empty string. Escape or a terminal that detaches while
waiting yields `nil`. If another prompt is already open, tmux leaves it
in place and the second future also yields `nil`. A client already
missing at lookup raises `:babashka.tmux/client-not-found`.

tmux parses a fixed command block before inserting the answer, so the
response stays data. Treat it as untrusted input in subsequent commands.
Avoid secrets because tmux can retain answers in prompt history.

The driver checks the terminal name and PID once a second while waiting.
This releases the waiting process on older tmux versions after a detach.
If the server map has a `:timeout-ms`, allow time for a human reply.
A timeout stops the sender and can leave the prompt on screen.

### Interactive menus

`display-menu!` takes the exact `:name` of an attached, writable terminal
from `list-clients`. The caller can use a control connection. This example
offers two actions in the terminal's current window.

```clojure
(def menu
  (tmux/display-menu! srv client
    [{:label "Next pane" :key "n" :command ["select-pane" "-t" ":.+"]}
     :separator
     {:label "Toggle zoom" :key "z" :command ["resize-pane" "-Z"]}]
    {:title (tmux/fmt "Window #{window_name}")}))
```

Each item has a label, an optional shortcut key and one trusted tmux
command as a vector of single-line strings. Use `:separator` between groups.
The title and labels are literal by default, including hashes and leading
dashes. Use `tmux/fmt` for trusted display formats. The driver quotes
each command argument and protects it from the menu's format expansion.
The selected command still applies its own rules for shell text, targets
and formats. Keep untrusted text out of executable arguments.

The call validates the destination and items, then returns a future for
the display command. Dereference it to check for process errors. On
tmux 3.5a and 3.7c it resolves to `nil` after dismissal. On 3.8 it can
resolve to `nil` while the menu is still visible. To confirm a selection,
check the effect of the command. Escape dismisses the menu without
running an item. A client can detach after validation, and the terminal
may lack space to show the menu.

### Terminal popups

`display-popup!` opens a program on the writable terminal named by
`:name` from `list-clients`. It returns a future and uses a separate
tmux process so the caller can keep using its control connection.

```clojure
(def popup
  (tmux/display-popup! srv client
    {:title (tmux/fmt "Session #{session_name}")
     :width "75%" :height 10
     :cmd ["printf" "%s" "Press Escape to dismiss"]}))

;; After the user presses Escape
@popup  ;;=> {:exit 0}
```

Use `:cmd` for an argument vector or `:shell` for trusted shell text.
The driver shell-quotes a single executable name because tmux runs one
argument through a shell. Omit both to use the session default. Set
`:env` to a map of environment variables. The working directory
(`:cwd`) and title are literal unless wrapped in `tmux/fmt`. Width and
height accept positive cell counts or percentages such as `"75%"`.

| `:close-on` | When the popup closes |
|---|---|
| `:manual` (default) | The user dismisses it, for example with Escape. Output stays visible after the program exits. |
| `:exit` | The program exits with any status. |
| `:success` | The program exits with status zero. Failure output stays visible for inspection. |

Use `(tmux/clear-overlay! srv client)` to dismiss the terminal's **current
overlay**. This can also close a menu or a newer popup. A client can
detach or replace its overlay between the lookup and the command.

The future reports the status tmux returned when the popup closed.
Both closing a running program and losing the terminal can produce
`{:exit 129}`. A zero status does not guarantee that the popup opened.
For example, tmux can skip it if another overlay is already visible.
Command diagnostics and timeouts raise errors. A server `:timeout-ms`
can end the wait while the popup is still visible.

### Client messages and history

`display-message!` takes an exact client name from `list-clients`. For a
terminal client, the message appears on the status line. Plain strings
skip tmux format and time expansion. Wrap trusted expressions in `tmux/fmt`
to expand them in the recipient's session.

```clojure
(when-let [client (:name (first (filter :tty (tmux/list-clients srv))))]
  (tmux/display-message! srv client
                         (tmux/fmt "Ready in #{session_name} at %H:%M")
                         {:delay-ms 2000}))
(take 5 (tmux/show-messages srv))
```

Terminal messages use the session's `display-time` unless you pass
`:delay-ms`. Zero waits for a key. Use `:ignore-keys? true` with a positive
delay to prevent early dismissal. `:no-freeze? true` keeps the pane updating
while the message is visible and requires `display-message -C`. Unsupported
flags raise `:babashka.tmux/unsupported`. Terminal styling such as `#[bold]`
can still affect how the status line looks.

Control clients receive a `:message` notification. Its `:text` preserves
the spacing and UTF-8 printed by tmux, which may escape control characters.
Terminal display options don't apply and raise `:babashka.tmux/invalid-target`.

```clojure
(require '[clj-tmux.control :as control])

(tmux/with-temp-server [srv]
  (let [{s :session-id} (tmux/new-session! srv {:cmd ["cat"]})]
    (control/with-connection [conn srv {:session s}]
      (let [client (:name (first (tmux/list-clients srv)))
            result (promise)]
        (control/add-listener! conn :messages
          #(when (= :message (:type %)) (deliver result (:text %))))
        (tmux/display-message! (control/server conn) client "100% ready")
        (deref result 3000 :timeout)))))
;;=> "100% ready"
```

The wrapper rejects a missing destination with `:babashka.tmux/client-not-found`.
The client can detach between the check and delivery. A successful call
returns `nil` and does not confirm receipt. Control recipients use a separate
sending process so a message sent to the same connection reaches listeners.

`show-messages` returns a vector of log lines, newest first, across the
whole server. It includes commands, diagnostics and terminal status messages.
The log can contain sensitive arguments. It isn't a delivery record for
control notifications. A zero `message-limit` disables logging. tmux 3.5a
requires an attached client for this read. Versions 3.7c and 3.8 also
support it on a detached server.

## Input and output

```clojure
(tmux/send-keys! srv "%0" ["ls" "Space" "-la" "Enter"])   ; key names
(tmux/send-keys! srv "%0" "SELECT 1;" {:literal? true})    ; text
(tmux/send-keys! srv "%0" "C-c")

(tmux/capture-pane srv "%0")                               ; visible screen
(tmux/capture-pane srv "%0" {:start "-" :join? true})      ; all scrollback, wrapped lines joined
(tmux/capture-pane srv "%0" {:escapes? true})              ; with colours
```

Use `send-prefix!` to forward the session's configured prefix. To inspect
scrollback without typing into the running program, enter copy mode and
send copy-mode commands. The ordinary capture still reads the underlying
screen. Capture with `:mode? true` to see the scrolled view.

```clojure
(when (tmux/supports-flag? srv "capture-pane" "-M")
  (tmux/copy-mode! srv "%0" {:page :up})
  (try
    (tmux/send-keys! srv "%0" "history-top" {:copy-mode? true})
    (tmux/capture-pane srv "%0" {:mode? true})
    (finally (tmux/send-keys! srv "%0" "cancel" {:copy-mode? true}))))
```

### Paste buffers

Use `load-buffer!` to send long or multiline text over stdin. You can
rename the buffer in place before pasting it.

```clojure
(tmux/load-buffer! srv "line one\nline two\n" {:name "draft"})
(tmux/rename-buffer! srv "draft" "msg")
(tmux/paste-buffer! srv "%0" {:name "msg" :bracketed? true :keep-lf? true :delete? true})
```

`rename-buffer!` preserves the bytes on the server and returns `nil`.
Both names are literal, nonempty strings. Use a new name without
backslashes or control characters for compatibility across tmux versions.
Renaming an existing buffer to itself leaves it unchanged.

A missing source raises `:babashka.tmux/buffer-not-found`. An occupied
destination raises `:babashka.tmux/buffer-exists` unless you pass
`{:replace? true}` as the last argument. Coordinate concurrent writers
to the same names. Another client can create a buffer between the name
check and the rename, and tmux will overwrite it.

See also `set-buffer!`, `show-buffer`, `save-buffer!`, `list-buffers`
and `delete-buffer!`.

### Client keys

`send-keys!` targets a pane. With `:literal? true` it types text such as
`"F12"`. Without that option it can send the F12 key to the program in the
pane. Neither path runs the client's root-table F12 binding.

`send-client-keys!` sends keys through an attached client's key tables.
Pass the exact `:name` from `list-clients`. The destination can be a
terminal client or a control client. This example creates an isolated
server and runs a binding on its only client.

```clojure
(require '[clj-tmux.control :as control])

(tmux/with-temp-server [srv]
  (let [{s :session-id} (tmux/new-session! srv {:name "demo" :cmd ["cat"]})]
    (control/with-connection [conn srv {:session s}]
      (let [client (:name (first (tmux/list-clients srv)))]
        (tmux/bind-key! srv "F12" ["wait-for" "-S" "received"]
                        {:table "root"})
        (tmux/send-client-keys! (control/server conn) client "F12")
        (tmux/wait-for! srv "received" {:timeout-ms 3000})
        :binding-ran))))
```

You can also pass a sequence of keys. Unbound keys may reach the client's
active pane. Use trusted keys and check the binding's effect separately.
The call returns `nil` when tmux accepts the request. The client can detach
between the check and delivery.

The wrapper checks for `send-keys -K -c` and rejects a missing or read-only
client. Those errors have types `:babashka.tmux/unsupported`,
`:babashka.tmux/client-not-found` and `:babashka.tmux/read-only-client`.
Passing `:client` to the pane API raises `:babashka.tmux/invalid-target`.
Raw tmux can silently ignore an absent client. On 3.8, bindings sent over a
different control client can expand `#{client_name}` against the sender.
The wrapper uses a separate subprocess for delivery on all versions.

## Options, environment and hooks

```clojure
(tmux/set-option! srv "remain-on-exit" "on" {:scope :pane :target "%0"})
(tmux/set-option! srv "@owner" "me" {:scope :global})
(tmux/show-option srv "@owner" {:scope :global})  ;=> "me"
(tmux/show-options srv {:scope :server})          ;=> {"buffer-limit" "50", ...}

(tmux/set-environment! srv "API_URL" "http://localhost:3000" {:target "$0"})
(tmux/show-environment srv {:global? true})

(tmux/set-hook! srv "pane-died" "run-shell 'notify-send died'" {:scope :global-window})
(tmux/show-hooks srv {:scope :global-window})
```

Scopes: `:server`, `:global`, `:session` (default), `:window`,
`:global-window`, `:pane`.

### Configuration and key bindings

```clojure
(tmux/source-file! srv "/tmp/work.conf" {:parse-only? true :verbose? true})
(tmux/source-string! srv "set-option -g status off\n")
(tmux/bind-key! srv "g" ["select-window" "-t" ":0"] {:table "prefix" :note "First window"})
(tmux/list-keys srv)                       ; vector of bind-key command lines
(tmux/unbind-key! srv "g" {:table "prefix"})
```

Load only trusted tmux configuration. It can run shell commands.
`source-file!` accepts a path or vector of paths. `source-string!` uses stdin.
`:parse-only? true` checks syntax without running the commands.

### Server jobs

`run-shell!` runs a foreground job on the tmux server and waits for
the result. It uses a separate tmux client so other calls can keep using
a control connection. No attached terminal is needed.

```clojure
(tmux/with-temp-server [srv]
  (tmux/new-session! srv {:cmd ["cat"]})
  [(tmux/run-shell! srv {:cmd ["printf" "%s" "$HOME #{pane_id}"]})
   (tmux/run-shell! srv {:shell "printf '%s' \"$PWD\"" :cwd "/"})])
;;=> [{:exit 0 :out "$HOME #{pane_id}\n"} {:exit 0 :out "/\n"}]
```

Choose exactly one command form.

- `:cmd` takes a vector of strings for an external program and its arguments.
  tmux runs one shell string, so the driver quotes each argument and uses
  `exec`. Use a path such as `./-tool` for an executable starting with a dash.
- `:shell` takes trusted shell text, including shell builtins and pipelines.
  Both forms keep tmux formats literal. The shell still interprets shell
  syntax in `:shell`.

An optional `:cwd` must be an absolute path. The job changes directory
before running the command and exits with status 1 if that fails. Native
`run-shell -c` can silently fall back to the home directory.

`:out` is tmux's text output. tmux adds a newline to an unterminated
line. It discards stderr by default. Set `:include-stderr? true` to merge
stderr into `:out` on 3.7c and 3.8. This requires `run-shell -E` and raises
`:babashka.tmux/unsupported` on 3.5a. A failed job returns its status in
`:exit` and tmux appends a diagnostic that can include the entire command.
Avoid secrets in command arguments and logs.

tmux errors and timeouts throw. A `:timeout-ms` override limits how long
the client waits. The server job can continue after a timeout. To keep a
result while doing other work, call `run-shell!` inside a Clojure `future`.
The raw `-b` and `-t` flags can put output into a pane's view mode.

### Format conditions

`if-format!` asks tmux to choose one command in the context of an exact
pane ID. This example checks the inactive pane and prints its ID.

```clojure
(tmux/with-temp-server [srv]
  (let [{p :pane-id} (tmux/new-session! srv {:cmd ["cat"]})
        {q :pane-id} (tmux/split-window! srv p {:cmd ["cat"]})]
    (tmux/if-format! srv q (tmux/fmt "#{pane_active}")
                     ["display-message" "-p" "active #{pane_id}"]
                     ["display-message" "-p" "inactive #{pane_id}"])))
;;=> "inactive %1\n"
```

The condition must be a trusted `tmux/fmt` expression. tmux treats an
empty expansion or one starting with `0` as false. The text `false` is
true. This uses `if-shell -F`, which tests the expanded string. A format
can itself run shell commands.

Each branch is one trusted tmux command vector of single-line strings.
The driver quotes each argument, including a standalone `";"`. The
selected command still applies its own format and shell rules. For
example, add `-l` to `display-message` to print literal hashes. Both
branches default to the requested pane. An explicit branch target wins.

The call returns the selected command's stdout and throws on tmux errors.
Omit the last vector to do nothing and return `""` on false. A missing
pane raises `:babashka.tmux/pane-not-found`. The driver checks the pane
ID inside tmux because a missing target can otherwise select the active
pane. A dedicated client runs the conditional, so client-specific formats
can differ from those on an attached control connection.

### Shell conditions

Use `if-shell!` to choose a tmux command based on a program's exit status.
The test runs on the tmux server and the chosen command defaults to the
specified pane. For example, check for an executable before sending a
status message.

```clojure
(tmux/with-temp-server [srv]
  (let [{p :pane-id} (tmux/new-session! srv {:cmd ["cat"]})]
    (tmux/if-shell! srv p {:cwd "/" :cmd ["test" "-x" "bin/sh"]}
                    ["display-message" "-p" "#{pane_id} has a shell"]
                    ["display-message" "-p" "Shell unavailable"])))
;;=> "%0 has a shell\n"
```

Use `:cmd` for an external program or `:shell` for trusted shell text,
as in [server jobs](#server-jobs). The driver preserves literal tmux
formats in both. Supply an absolute `:cwd` when the directory matters.
The test runs separately from the program in the pane.

Exit zero selects the first command. Any other exit, including failure
to change directory or start the requested program, selects the second.
tmux discards the test's output. The call returns the selected command's
stdout, or `""` if the test fails and you omit the second command.
Errors from the selected tmux command throw.

The driver checks the exact pane ID before starting the test and again
before running a branch. If the pane disappears while the test runs,
the branch raises `:babashka.tmux/pane-not-found` instead of acting on
the active pane. The test may already have had side effects. A
`:timeout-ms` override limits the wait and cannot guarantee cancellation.
The call waits for completion on a separate client. Use a Clojure `future`
to keep working while waiting for the result.

## Literal text and tmux formats

Plain names, titles and paths in the table below keep their literal hashes.
Use `tmux/fmt` when tmux should expand an expression. Only wrap trusted
expressions because some tmux formats can run shell commands.

```clojure
(tmux/rename-window! srv "@0" "#{session_name}")             ; literal text
(tmux/rename-window! srv "@0" (tmux/fmt "#{session_name}"))  ; session name
(tmux/set-pane-title! srv "%0" (tmux/fmt "#{pane_id} #{pane_current_command}"))
(tmux/split-window! srv "%0" {:cwd (tmux/fmt "#{pane_current_path}")})
```

The following behavior was checked with tmux 3.5a, 3.7c and 3.8.

| Argument | tmux behavior | Library API |
|---|---|---|
| Session and window names on creation and rename, including the first window | Expands formats | Literal by default, accepts `fmt` |
| Pane title, `:cwd` on creation and respawn, `save-buffer!` path | Expands formats | Literal by default, accepts `fmt` |
| `display-message!` text | Expands formats and time without `-l` | Uses `-l` unless passed `fmt` |
| `command-prompt!` label and initial text | Splits on commas and expands time and formats | Literal single-line strings |
| `if-format!` condition | Tests the expanded format with `if-shell -F` | Requires `fmt` |
| `run-shell!` and `if-shell!` command and directory | Expands formats in command text and, on 3.8, `run-shell -c` | Preserves literal hashes and checks the directory with `cd` |
| `display-menu!` title and labels | Expands formats and renders styles | Literal by default, accepts `fmt` |
| `display-popup!` title and working directory | Expands formats and renders title styles | Literal by default, accepts `fmt` |
| `break-pane!` name and paste buffer names | No expansion | Plain strings |
| `source-file!` paths | Expands formats with `-F` | Use `:format? true` to opt in. Glob patterns still apply. |

**Migration.** If you relied on implicit expansion of names, pane titles or
save paths, wrap each expression in `tmux/fmt`. Remove any manual doubling
of hashes from literal values. Queries, filters, `:extra` formats and raw
commands retain their original tmux semantics.

## Formats, channels and raw commands

```clojure
(tmux/query srv "%0" "#{pane_current_path} #{pane_pid}")

(def waiter (future (tmux/wait-for! srv "built" {:timeout-ms 5000})))
(tmux/wait-for! srv "built" {:signal? true})
@waiter

(tmux/tmux! srv "display-message" "-p" "a" ";" "display-message" "-p" "b")
;;=> "a\nb\n"
```

`tmux!` runs any command. A `";"` argument separates commands.
`wait-for!` uses a dedicated tmux client, so another thread can query the
server or signal the channel through the same server map. `wait-for!` and
`tmux!` accept `:timeout-ms` to override the server default.

A timeout ends the caller's wait. The library stops a timed-out subprocess
client, but a command already sent to tmux may still take effect. Check the
resulting state before retrying a change. For a sequence, the timeout applies
to each control command or to the entire subprocess invocation.

### Structured command batches

Use `tmux/batch!` when you need each command's output separately. Pass a
server map or `(control/server conn)` and a finite sequence of vectors.
One vector is one command. A standalone `";"` is a literal argument.

```clojure
(tmux/batch! srv
  [["display-message" "-p" ";"]
   [{:in "first\nsecond" :timeout-ms 2000} "load-buffer" "-b" "demo" "-"]
   ["show-buffer" "-b" "demo"]])
;;=> [{:index 0 :out ";\n"}
;;    {:index 1 :out ""}
;;    {:index 2 :out "first\nsecond"}]
```

Use string arguments and put any options first in the command vector.
`:in` supplies a string on stdin. Supply it explicitly when the command
reads stdin. `:timeout-ms` overrides the server's response timeout for that
command. Each command uses the usual [transport rules](#control-mode).
For example, stdin and line breaks in arguments use a separate process.
Later commands can still use the control connection.

The driver checks the structure, options and NUL-free arguments of all
vectors up front. tmux checks command names, flags and targets during
execution. Commands run one at a time, with a separate reply for each.
Other calls can interleave, including calls on the same control connection.
There is no rollback. An empty batch returns `[]`.

On the first error, `batch!` throws `ex-info` and stops. The exception
preserves the original cause and error type when available. For example,
if command 1 fails in a three-command batch, `ex-data` might include

```clojure
{:type :babashka.tmux/error
 :index 1
 :status :failed
 :completed [{:index 0 :out "ok\n"}]
 :unsent [2]}
```

Indexes start at zero. `:completed` holds the successful results in order.
`:unsent` lists indexes the driver knows it skipped.

| Status | Meaning |
|---|---|
| `:not-sent` | Invalid command vector or already closed control client. The failing index is in `:unsent`. A validation error leaves the entire batch unsent. |
| `:failed` | tmux reported failure. Earlier effects can remain. |
| `:indeterminate` | A timeout, disconnect during a command or other transport error left the result uncertain. Check server state before deciding whether to retry. |

The driver never retries a batch command automatically. A late control
reply belongs to the original request. A known disconnect also stops the
batch before any remaining subprocess commands. Input options are omitted
from the error data, but command arguments and output may contain secrets.

## Pane input and output

`clj-tmux.io` watches one pane and delivers text to it. Both sides are
pluggable: write your own sources, handlers and input strategies, or use the
built-in ones.

```clojure
(require '[clj-tmux.io :as io])

(def w (io/watch srv "%0"
         {:sources  [(io/capture-source {:interval-ms 100})]
          :handlers {:ready (io/compose (io/strip-ansi)
                                        (io/stable {:ms 500})
                                        (io/matcher {:prompt #"(?m)^\$ *$"}))}
          :on-event (fn [handler-key event] (prn handler-key (:type event)))}))

;; block until the screen is stable and shows a prompt
(io/await w :ready (fn [[_ st m]] (and (:stable? st) (get-in m [:matches :prompt])))
          {:timeout-ms 10000})

(io/send! srv "%0" "echo hello" (io/submit (io/sanitize (io/paste))))
;;=> {:status :submitted}

(io/stop! w)
```

**Events** are maps with `:type`, `:pane` and `:at`. Sources emit `:screen`,
`:tick`, `:output` and `:exit`; handlers add their own.

**Sources** are `(fn [{:keys [server pane]} emit!] stop-fn)`.

- `capture-source` polls the screen. It emits `:screen` on change, `:tick`
  otherwise, and `:exit` when the program exits or the pane is gone.
- `pipe-source` streams raw output through `pipe-pane` as `:output`.

**Handlers** are `{:init (fn [ctx] state) :handle (fn [state event] {:state s :emit [...]})}`,
built with `handler` and `result`. `compose` runs handlers as a pipeline;
built-in handlers forward what they receive.

- `strip-ansi` removes escape sequences.
- `diff` emits `:changed` rows.
- `stable` emits `:stable` after a quiet period.
- `matcher` emits `:match`/`:unmatch` for named regex, substring or function rules.
- `recorder` writes events to a file.

`read-events` and `replay` run handlers over recorded events without tmux:

```clojure
(io/replay (io/matcher {:done "DONE"}) (io/read-events "session.edn"))
;;=> {:state {:matches {:done "DONE"}}, :emitted [...]}
```

**Watchers** handle events in order on one thread. Read handler state with
`state`, block on it with `await`, or wait for an event with `next-event`.
Both throw `ex-info` with `:type :babashka.tmux.io/timeout`.

**Input strategies** are `(fn [server pane text] result)`, called by `send!`.

- `keys` types text with `send-keys -l`, optionally in chunks.
- `paste` loads the text over stdin and pastes it, bracketed when the program
  asked for it, with LF kept.
- `sanitize` normalizes line endings and rejects control characters.
- `submit` delivers, optionally waits for `:verify` and checks `:guard`, then
  sends Enter. It returns `:not-sent`, `:sent-not-submitted`, `:submitted` or
  `:indeterminate`.

Handlers for specific programs, such as agent TUIs, belong in separate
libraries built on these interfaces.

## Control mode

`clj-tmux.control` is a tmux control mode client (`tmux -C`): one
persistent connection, attached to a session, that runs commands and reports
notifications as they happen.

```clojure
(require '[clj-tmux.control :as control])

(def conn (control/connect srv {:session "$0"}))

(control/command! conn ["display-message" "-p" "#{session_name}"])
;;=> "work\n"

;; run the clj-tmux API over the connection
(def srv* (control/server conn))
(tmux/list-panes srv* {:all? true})

(control/add-listener! conn :log prn)
;; {:type :output, :pane "%0", :text "hello\r\n"}
;; {:type :window-add, :args ["@3"], :line "%window-add @3"}

(control/close! conn)
```

- A connection avoids starting a process for each query. In one macOS run,
  100 queries took about 4 ms over control mode and 400 ms as subprocesses.
- The client attaches with `ignore-size`, so it never resizes windows.
- With `(control/server conn)`, calls that need stdin, pass LF or CR in an
  argument, disable escaping, or include `kill-server`, `show-buffer` or
  `wait-for` run as a subprocess. NUL cannot appear in an argument.
- [Client keys](#client-keys) also use a subprocess for delivery to keep
  the recipient's binding context.
- [Messages to control clients](#client-messages-and-history) use a
  subprocess so the message arrives outside the command reply.
- [Terminal prompts](#terminal-prompts), [interactive menus](#interactive-menus)
  and [terminal popups](#terminal-popups) use a separate process so the
  connection remains available while tmux waits for the user.
- `source-file`, `if-shell`, `run-shell` and their aliases `source`, `if` and
  `run` use a separate client, including in `control/command!`. Nested
  commands can generate extra replies that would be mistaken for
  responses to concurrent calls.
  Pass explicit targets when using raw commands. With raw `if-shell -t`
  the target applies only to the condition. [Format conditions](#format-conditions)
  and [shell conditions](#shell-conditions) also set the default pane for
  the selected command.
- Notifications are delivered in order on a separate thread. A listener can
  query the same connection or call `control/close!` from a callback.
  Keep callbacks short. When the queue reaches the `:notification-limit`
  passed to `connect` (default 4096), the next notification closes the
  client. Listeners receive the queued events
  followed by `:exit` with the reason `Control notification queue full`.
  The server and panes keep running.
- `%output` only reaches clients attached to the pane's session, so use one
  connection per session.
- `output-source` is a `clj-tmux.io` source that streams `:output` for
  a pane without polling.
- Calling `control/close!` more than once is safe. As soon as shutdown
  starts, `control/open?` returns false and pending control commands fail
  with `:type :babashka.tmux.control/closed`. A command may already have
  run even if its reply never arrived.
- Listeners receive one final `:exit` event. Its `:reason` describes what
  ended the connection, such as `Control connection closed` for an explicit
  close or `Control connection write failed` for a broken pipe. A listener
  that calls `control/close!` receives the event after its callback returns.

### Watching tmux formats

Use `control/subscribe!` to watch a format on an open connection. Register
the listener first so it can receive the first sample.

```clojure
(control/with-connection [conn srv {:session "$0"}]
  (control/add-listener! conn :log
    (fn [{:keys [type name pane-id value]}]
      (when (= :subscription-changed type)
        (prn name pane-id value))))
  (control/subscribe! conn "commands" :panes "#{pane_current_command}")
  (control/subscribe! conn "session" "#{session_name}")
  ;; Read immediately if needed. The subscriptions keep running.
  (prn (tmux/query (control/server conn) "%0" "#{pane_current_command}"))
  (Thread/sleep 3000)
  (control/unsubscribe! conn "commands"))
```

A pane event looks like this, with the usual `:line` and `:args` omitted.

```clojure
{:type :subscription-changed :name "commands" :session-id "$0"
 :window-id "@1" :window-index 2 :pane-id "%0" :value "vim"}
```

- The target defaults to `:session`. Use `:windows` or `:panes` for every
  window or pane in the attached session, or pass one ID such as `"@1"`
  or `"%0"`. Fields that don't apply are `nil`. The string `:value` keeps
  spaces, punctuation and UTF-8, including an empty result. Use trusted
  formats whose expansions stay on one line. tmux writes the value directly
  into the line-based control protocol.
- tmux samples about once per second. The first value arrives asynchronously
  and short-lived changes between samples may be missed. An immediate
  `tmux/query` and the first event can report the same value.
- Subscriptions follow the client's attachment. After `switch-client!`,
  explicit IDs outside the new session go quiet. Read current state again
  if needed, since an unchanged value may produce no event.
- Names use ASCII letters, digits, dots, underscores and hyphens. Reusing a
  name on the same connection replaces its target and format. Removing it
  leaves other names and other clients alone. Queued events may still
  arrive. Removing a listener leaves subscriptions active. Disconnecting
  drops them all, so subscribe again on a new connection.
- Both operations require `refresh-client -B`. If tmux doesn't advertise
  that flag, they throw with `:type :babashka.tmux.control/unsupported`.

## Errors

A failed command throws `ex-info`:

```clojure
{:type :babashka.tmux/error   ; or :babashka.tmux/no-server
 :cmd ["tmux" "-u" "-L" "demo" "-f" "/dev/null" "capture-pane" "-p" "-t" "%9"]
 :exit 1
 :out ""
 :err "can't find pane: %9\n"}
```

Incomplete records and unexpected field counts raise
`:babashka.tmux/malformed-output` with a `:reason`. The exception omits
the raw field values. If a create command returns malformed IDs, check
the server state before retrying because the object may already exist.

Timeout exceptions carry `:timeout-ms`, `:cmd` and either
`:babashka.tmux/timeout` (subprocess) or `:babashka.tmux.control/timeout`
(control mode).

`no-server?` tests for `:babashka.tmux/no-server`. Object lists are empty
when no server is running. Some tmux versions also support command discovery
without a running server.

## argv handling

- The driver rejects NUL in command arguments, global tmux options and
  attach targets with `:type :babashka.tmux/invalid-argument`. Both `tmux!`
  and `control/command!` check the entire argument list for NUL before
  sending the first command. Other errors can still leave earlier commands
  in effect.
- The typed functions protect positional arguments that start with a dash.
  For raw calls, include tmux's `--` yourself where needed, as in
  `(tmux/tmux! srv "set-buffer" "--" "-p")`.
- tmux reads an argument ending in `;` as a command separator. Such
  arguments get a backslash before the final `;`, which tmux removes. A
  value that is only `;` is data, except in `tmux!` and
  `control/command!`, where a `";"` argument separates commands.
- tmux is run with `-u`. Without it, when the environment names no UTF-8
  locale, tmux replaces non-ASCII characters and tabs in its output with `_`.
- A one-item `:cmd` is shell-quoted (see above).
- `load-buffer!` passes text on stdin.

## Development

Run both transports against the tmux on your `PATH`. CI uses Babashka
1.13.231, Java 21 for the JVM run and clj-kondo 2026.12.07. The
`bb clojure` command launches JVM Clojure using the project's `deps.edn`.

```sh
script/test bb test
script/test bb jvm-test
bb lint
bb jar
bb smoke
```

`bb jar` builds the library and its Maven POM. `bb smoke` runs the
[downstream example](test/consumer/smoke.clj) from a temporary directory
on both runtimes with the jar as the only source of clj-tmux. See the
[release guide](RELEASING.md) and [changelog](CHANGELOG.md).

Tests use random private sockets and an empty tmux config by default.
`script/test` also isolates the socket directory, unsets `EDITOR` and
`VISUAL` so tmux keeps its default key mode, stops any remaining test
servers and fails on leaks or uncaught thread exceptions in the output.
The 100 individual queries and the batch of 50 commands check the returned
pane IDs on both transports. Timings are diagnostic and can vary with
machine load.

Linux CI builds tmux 3.5a, 3.7c and 3.8 from release archives verified by
SHA-256. It runs Babashka on all three, repeats the timeout and shutdown
tests on 3.8 and runs the JVM suite on 3.8. macOS uses Homebrew's current
tmux. The jobs log the versions they run.

CI caches Maven and Git dependencies by OS, architecture, runtime,
Babashka version and the contents of `bb.edn` and `deps.edn`. When either
file changes, CI can reuse earlier downloads for the same platform and
runtime. Release builds only restore an exact JVM cache match from
`main`. Preparation fetches any missing dependencies. If preparation
fails, CI waits 5 seconds and tries Google's Maven Central mirror. A
second retry uses `repo.maven.apache.org` after 15 seconds. Each successful
prefetch populates the local Maven cache and is checked with the original
command. Tests run once after preparation succeeds.

To run preparation separately or check the retry logic offline, use

```sh
script/prepare-test-deps babashka
script/prepare-test-deps jvm
script/prepare-test-deps build
script/test-prepare-deps  # simulates success, retries and failure offline
```

To reproduce one Linux job on Ubuntu, choose a version and build it into
a temporary directory. The build leaves the system tmux in place.

```sh
sudo apt-get install build-essential bison libevent-dev libncurses-dev pkg-config
bin=$(mktemp -d)
script/build-tmux 3.5a "$bin"
PATH="$bin:$PATH" script/test bb test
```

Before release, record the local tmux versions and transports tested.
Check Linux and macOS CI separately on the exact revision proposed for
release. A green run on an earlier commit covers only that commit.

## License

MIT
