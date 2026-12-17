# Options, hooks and server jobs

Examples use `tmux` for `clj-tmux.core` and `srv` for a [server map](servers.md#server-maps).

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

## Configuration and key bindings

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

## Server jobs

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
`:clj-tmux.core/unsupported` on 3.5a. A failed job returns its status in
`:exit` and tmux appends a diagnostic that can include the entire command.
Avoid secrets in command arguments and logs.

tmux errors and timeouts throw. A `:timeout-ms` override limits how long
the client waits. The server job can continue after a timeout. To keep a
result while doing other work, call `run-shell!` inside a Clojure `future`.
The raw `-b` and `-t` flags can put output into a pane's view mode.

## Format conditions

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
pane raises `:clj-tmux.core/pane-not-found`. The driver checks the pane
ID inside tmux because a missing target can otherwise select the active
pane. A dedicated client runs the conditional, so client-specific formats
can differ from those on an attached control connection.

## Shell conditions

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
the branch raises `:clj-tmux.core/pane-not-found` instead of acting on
the active pane. The test may already have had side effects. A
`:timeout-ms` override limits the wait and cannot guarantee cancellation.
The call waits for completion on a separate client. Use a Clojure `future`
to keep working while waiting for the result.
