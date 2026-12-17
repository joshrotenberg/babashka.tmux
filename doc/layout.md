# Sessions, windows and panes

Examples use `tmux` for `clj-tmux.core` and `srv` for a [server map](servers.md#server-maps).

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

## Floating panes

`new-pane!` creates a pane above the tiled layout in the target pane's
window. It has a regular pane ID and works on a detached server. You
can send keys, capture output and use `kill-pane!` as with a tiled pane.
For an overlay on one particular terminal, see [terminal popups](terminal-ui.md#terminal-popups).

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

## Pane marks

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

## Navigation and clients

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
