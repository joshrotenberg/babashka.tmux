# Errors

Errors are `ex-info` with a `:type`. The keywords keep the library's original
`babashka.tmux` prefix. Failed deliveries from the `clj-tmux.io` input
strategies carry a [`:status`](input-output.md#watching-a-pane-and-delivering-text).

A failed command also carries its argv and output:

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

## Error types

| Type | Meaning |
|---|---|
| `:babashka.tmux/error` | tmux reported a failure. See `:exit` and `:err`. |
| `:babashka.tmux/no-server` | No server is listening. |
| `:babashka.tmux/timeout` | A subprocess call exceeded its timeout. |
| `:babashka.tmux/malformed-output` | tmux returned an unexpected record. See `:reason`. |
| `:babashka.tmux/invalid-argument` | The driver rejected an argument before running the command. |
| `:babashka.tmux/invalid-target` | The target is missing, or is the wrong kind of object for the call. |
| `:babashka.tmux/unsupported` | This tmux version lacks the command or flag. |
| `:babashka.tmux/socket-path-too-long` | The socket path exceeds the OS limit. |
| `:babashka.tmux/pane-not-found` | The exact pane ID no longer exists. |
| `:babashka.tmux/client-not-found` | No attached client has that name. |
| `:babashka.tmux/read-only-client` | The client cannot accept input. |
| `:babashka.tmux/buffer-not-found`, `:babashka.tmux/buffer-exists` | The source of a buffer rename is missing, or its new name is taken. |
| `:babashka.tmux/mark-failed` | tmux ignored a request to mark a pane. |
| `:babashka.tmux/missing-env`, `:babashka.tmux/invalid-env` | `locate` could not read a variable. See `:variable`. |
| `:babashka.tmux/server-changed` | The server differs from the one `TMUX` names. |
| `:babashka.tmux/inconsistent-snapshot` | The server changed during a snapshot. See `:reason`. |
| `:babashka.tmux/invalid-batch` | A [batch](formats-and-commands.md#structured-command-batches) has an invalid structure. |
| `:babashka.tmux/batch-failed` | A batch command failed with an error that has no type of its own. |
| `:babashka.tmux.control/attach-failed` | The control client could not attach. |
| `:babashka.tmux.control/closed` | The control connection is closed. |
| `:babashka.tmux.control/timeout` | A control command exceeded its timeout. |
| `:babashka.tmux.control/invalid-subscription`, `:babashka.tmux.control/unsupported` | The [subscription](control-mode.md#watching-tmux-formats) is invalid, or tmux lacks the feature. |
| `:babashka.tmux.io/timeout` | `await` or `next-event` timed out. |
| `:babashka.tmux.lifecycle/unavailable` | A lifecycle watcher could not read the server. |

`with-temp-server` reports setup and cleanup failures with types in the
`babashka.tmux.impl.scope` namespace, such as
`:babashka.tmux.impl.scope/startup-failed`.
