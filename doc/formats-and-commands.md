# Formats and raw commands

Examples use `tmux` for `clj-tmux.core` and `srv` for a [server map](servers.md#server-maps).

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

Queries, filters, `:extra` formats and raw commands keep their tmux
semantics.

## Queries, channels and raw commands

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

## Structured command batches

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
command. Each command uses the usual [transport rules](control-mode.md).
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

## Argument handling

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
- A one-item `:cmd` is [shell-quoted](layout.md).
- `load-buffer!` passes text on stdin.
