# Prompts, menus and popups

These calls interact with a person at an attached terminal. Each takes the
exact client `:name` from `list-clients`.
Examples use `tmux` for `clj-tmux.core` and `srv` for a [server map](servers.md#server-maps).

## Interactive pane selection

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

A missing client raises `:clj-tmux.core/client-not-found`. The terminal
can detach or change focus between the lookup and the command.

## Terminal prompts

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
missing at lookup raises `:clj-tmux.core/client-not-found`.

tmux parses a fixed command block before inserting the answer, so the
response stays data. Treat it as untrusted input in subsequent commands.
Avoid secrets because tmux can retain answers in prompt history.

The driver checks the terminal name and PID once a second while waiting.
This releases the waiting process on older tmux versions after a detach.
If the server map has a `:timeout-ms`, allow time for a human reply.
A timeout stops the sender and can leave the prompt on screen.

## Interactive menus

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

## Terminal popups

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

## Client messages and history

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
flags raise `:clj-tmux.core/unsupported`. Terminal styling such as `#[bold]`
can still affect how the status line looks.

Control clients receive a `:message` notification. Its `:text` preserves
the spacing and UTF-8 printed by tmux, which may escape control characters.
Terminal display options don't apply and raise `:clj-tmux.core/invalid-target`.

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

The wrapper rejects a missing destination with `:clj-tmux.core/client-not-found`.
The client can detach between the check and delivery. A successful call
returns `nil` and does not confirm receipt. Control recipients use a separate
sending process so a message sent to the same connection reaches listeners.

`show-messages` returns a vector of log lines, newest first, across the
whole server. It includes commands, diagnostics and terminal status messages.
The log can contain sensitive arguments. It isn't a delivery record for
control notifications. A zero `message-limit` disables logging. tmux 3.5a
requires an attached client for this read. Versions 3.7c and 3.8 also
support it on a detached server.
