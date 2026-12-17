# Server snapshots

Examples use `tmux` for `clj-tmux.core` and `srv` for a [server map](servers.md#server-maps).

`(tmux/snapshot srv)` reads the whole server into ordinary immutable
Clojure maps. It also accepts a server from `control/server`. The result
contains no live connection. You can traverse it after the server exits.

| Key | Indexed by | Contents |
|---|---|---|
| `:server` | none | PID, start time, socket path and tmux version from `server-info` |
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

## Comparing snapshots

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
| Link | `:link-added`, `:link-removed`, `:link-replaced` | none |
| Pane | `:pane-created`, `:pane-removed`, `:pane-moved`, `:pane-resized`, `:pane-title-changed`, `:pane-died`, `:pane-respawned` | none |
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

## Watching lifecycle changes

`clj-tmux.lifecycle/watch` uses a [control connection](control-mode.md)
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
