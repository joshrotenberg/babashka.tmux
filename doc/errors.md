# Errors

Errors are `ex-info` with a `:type`. Each keyword's namespace is the
`clj-tmux` namespace that raises it, so `::tmux/error` matches when
`tmux` is your alias for `clj-tmux.core`. Failed deliveries from the `clj-tmux.io` input
strategies carry a [`:status`](input-output.md#watching-a-pane-and-delivering-text).

A failed command also carries its argv and output:

```clojure
{:type :clj-tmux.core/error   ; or :clj-tmux.core/no-server
 :cmd ["tmux" "-u" "-L" "demo" "-f" "/dev/null" "capture-pane" "-p" "-t" "%9"]
 :exit 1
 :out ""
 :err "can't find pane: %9\n"}
```

Incomplete records and unexpected field counts raise
`:clj-tmux.core/malformed-output` with a `:reason`. The exception omits
the raw field values. If a create command returns malformed IDs, check
the server state before retrying because the object may already exist.

Timeout exceptions carry `:timeout-ms`, `:cmd` and either
`:clj-tmux.core/timeout` (subprocess) or `:clj-tmux.control/timeout`
(control mode).

`no-server?` tests for `:clj-tmux.core/no-server`. Object lists are empty
when no server is running. Some tmux versions also support command discovery
without a running server.

## Error types

| Type | Meaning |
|---|---|
| `:clj-tmux.core/error` | tmux reported a failure. See `:exit` and `:err`. |
| `:clj-tmux.core/no-server` | No server is listening. |
| `:clj-tmux.core/timeout` | A subprocess call exceeded its timeout. |
| `:clj-tmux.core/malformed-output` | tmux returned an unexpected record. See `:reason`. |
| `:clj-tmux.core/invalid-argument` | The driver rejected an argument before running the command. |
| `:clj-tmux.core/invalid-target` | The target is missing, or is the wrong kind of object for the call. |
| `:clj-tmux.core/unsupported` | This tmux version lacks the command or flag. |
| `:clj-tmux.core/socket-path-too-long` | The socket path exceeds the OS limit. |
| `:clj-tmux.core/pane-not-found` | The exact pane ID no longer exists. |
| `:clj-tmux.core/client-not-found` | No attached client has that name. |
| `:clj-tmux.core/read-only-client` | The client cannot accept input. |
| `:clj-tmux.core/buffer-not-found`, `:clj-tmux.core/buffer-exists` | The source of a buffer rename is missing, or its new name is taken. |
| `:clj-tmux.core/mark-failed` | tmux ignored a request to mark a pane. |
| `:clj-tmux.core/missing-env`, `:clj-tmux.core/invalid-env` | `locate` could not read a variable. See `:variable`. |
| `:clj-tmux.core/server-changed` | The server differs from the one `TMUX` names. |
| `:clj-tmux.core/inconsistent-snapshot` | The server changed during a snapshot. See `:reason`. |
| `:clj-tmux.core/invalid-batch` | A [batch](formats-and-commands.md#structured-command-batches) has an invalid structure. |
| `:clj-tmux.core/batch-failed` | A batch command failed with an error that has no type of its own. |
| `:clj-tmux.control/attach-failed` | The control client could not attach. |
| `:clj-tmux.control/closed` | The control connection is closed. |
| `:clj-tmux.control/timeout` | A control command exceeded its timeout. |
| `:clj-tmux.control/invalid-subscription`, `:clj-tmux.control/unsupported` | The [subscription](control-mode.md#watching-tmux-formats) is invalid, or tmux lacks the feature. |
| `:clj-tmux.io/timeout` | `await` or `next-event` timed out. |
| `:clj-tmux.lifecycle/unavailable` | A lifecycle watcher could not read the server. |

`with-temp-server` reports setup and cleanup failures with types in the
`clj-tmux.impl.scope` namespace, such as
`:clj-tmux.impl.scope/startup-failed`.
