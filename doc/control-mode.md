# Control mode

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
- [Client keys](input-output.md#client-keys) also use a subprocess for delivery to keep
  the recipient's binding context.
- [Messages to control clients](terminal-ui.md#client-messages-and-history) use a
  subprocess so the message arrives outside the command reply.
- [Terminal prompts](terminal-ui.md#terminal-prompts), [interactive menus](terminal-ui.md#interactive-menus)
  and [terminal popups](terminal-ui.md#terminal-popups) use a separate process so the
  connection remains available while tmux waits for the user.
- `source-file`, `if-shell`, `run-shell` and their aliases `source`, `if` and
  `run` use a separate client, including in `control/command!`. Nested
  commands can generate extra replies that would be mistaken for
  responses to concurrent calls.
  Pass explicit targets when using raw commands. With raw `if-shell -t`
  the target applies only to the condition. [Format conditions](configuration.md#format-conditions)
  and [shell conditions](configuration.md#shell-conditions) also set the default pane for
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

## Watching tmux formats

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
