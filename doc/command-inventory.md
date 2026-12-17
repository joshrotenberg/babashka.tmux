# tmux command coverage

The 3.5a, 3.7c and 3.8 releases advertise 90, 91 and 92 commands respectively.
Of the 92 distinct command names, 75 have dedicated entry points here.
Use [tmux! or batch!](formats-and-commands.md#queries-channels-and-raw-commands) for
commands marked **raw** and for flags outside a wrapper's scope.

Names without a prefix refer to `clj-tmux.core`. The `control/` prefix
refers to `clj-tmux.control`. Each letter or digit in the last column
is a separate short flag used by at least one of the listed functions,
including flags the library sets internally. For example, `pt` means
`-p` and `-t`. The flags aren't necessarily valid together. Read the
function docstring for the Clojure options.

## Portability

- All rows apply on all three releases except `new-pane` (3.7c and 3.8)
  and `switch-mode` (3.8). Check `supports-command?` and `supports-flag?`
  on the target server. The tests use versions only to check this inventory.
- `capture-pane -M` for `:mode? true` is absent on 3.5a. On that release
  use a regular capture if the underlying screen is what you want.
- [Buffer renaming](input-output.md#paste-buffers) uses `set-buffer -n`. On
  3.7c and 3.8 tmux doubles backslashes in new names and rejects tabs
  and newlines. The wrapper rejects backslashes and control characters
  in new names on all releases. Terminal clipboard flags remain raw.
- [Client messages](terminal-ui.md#client-messages-and-history) use `display-message -l`
  for plain text. The `-C` flag for `:no-freeze?` is absent on 3.5a.
  On that release `show-messages` requires an attached client. On 3.7c
  and 3.8 a detached server can also return its log.
- The capability predicates describe what tmux advertises. For example,
  3.5a accepts `split-window -p 40` but omits `-p` from its help. Use
  `(tmux/split-window! srv pane {:size "40%"})` for the portable `-l` form.
- [Server jobs](configuration.md#server-jobs) use one shell string on all three
  releases. Extra `run-shell` arguments on 3.7c and 3.8 are tmux format
  parameters. The driver quotes each `:cmd` argument and uses a checked
  `cd` for `:cwd`. Only 3.7c and 3.8 advertise `-E` to include stderr.
  Background jobs, pane output and nested tmux commands remain raw.
- [Format conditions](configuration.md#format-conditions) use `if-shell -F` inside
  `source-file -t` so both the condition and the selected command use
  the same pane. Raw `if-shell` and `if` use a separate client to isolate
  nested command replies on all three releases.
- [Shell conditions](configuration.md#shell-conditions) use the exit status of
  a foreground job. The driver uses `if-shell -F` to check the pane ID
  before starting the job and again before running the selected command.
  Background conditions (`-b`) remain raw.
- [Terminal prompts](terminal-ui.md#terminal-prompts) ask for one line.
  On 3.5a and 3.7c the native command can keep waiting after the terminal
  detaches. The wrapper checks the client name and PID while waiting.
- [Interactive menus](terminal-ui.md#interactive-menus) run in a separate
  process. On 3.5a and 3.7c the display command waits for dismissal.
  On 3.8 it returns immediately.
- [Terminal popups](terminal-ui.md#terminal-popups) wait for dismissal on all
  three releases. All accept multiple command arguments, even though
  3.5a advertises only `[shell-command]`. The `-C` flag clears the
  terminal's current overlay, which may also be a menu.
- [Interactive pane selection](terminal-ui.md#interactive-pane-selection) checks
  the advertised meaning of `display-panes -t`. On 3.5a and 3.7c the target
  is a client and `-b` returns immediately. On 3.8 the target is a pane,
  the command returns immediately and the picker is shared with other viewers.
- [Floating panes](layout.md#floating-panes) require `new-pane`. tmux 3.7c
  uses interior geometry. On 3.8 explicit sizes and offsets include the
  border, and `new-pane -d` works despite its omission from the usage text.
  Only 3.8 advertises `move-pane -X` and `-Y` for repositioning.
- Use `:scope :window` with `set-option!` and `show-options` for the usual
  window option operations. The separate window-specific command names are
  raw. For [client key bindings](input-output.md#client-keys), the wrapper works
  around missing-client and sender-context behavior in tmux.

## Inventory

| tmux command | Public functions | Flags used |
|---|---|---|
| `attach-session` | `attach!`, `control/connect` | `dfrt` |
| `bind-key` | `bind-key!` | `NrT` |
| `break-pane` | `break-pane!` | `abdFnPst` |
| `capture-pane` | `capture-pane` | `aCeEJMNpqSt` |
| `choose-buffer` | raw | none |
| `choose-client` | raw | none |
| `choose-tree` | raw | none |
| `clear-history` | `clear-history!` | `t` |
| `clear-prompt-history` | raw | none |
| `clock-mode` | raw | none |
| `command-prompt` | `command-prompt!` | `Ipt` |
| `confirm-before` | raw | none |
| `copy-mode` | `copy-mode!` | `deut` |
| `customize-mode` | raw | none |
| `delete-buffer` | `delete-buffer!` | `b` |
| `detach-client` | `detach-client!` | `ast` |
| `display-menu` | `display-menu!` | `ctT` |
| `display-message` | `display-message!`, `command-prompt!`, `if-format!`, `if-shell!`, `query`, `session`, `window`, `pane`, `server-info`, `pane-identity`, `same-pane?` | `cCdlNpt` |
| `display-panes` | `display-panes!` | `bdt` |
| `display-popup` | `display-popup!`, `clear-overlay!` | `cCdeEhtTw` |
| `find-window` | raw | none |
| `has-session` | `has-session?` | `t` |
| `if-shell` | `if-format!`, `if-shell!` | `F` |
| `join-pane` | `join-pane!` | `bdfhlstv` |
| `kill-pane` | `kill-pane!` | `at` |
| `kill-server` | `kill-server!` | none |
| `kill-session` | `kill-session!` | `at` |
| `kill-window` | `kill-window!` | `at` |
| `last-pane` | `last-pane!` | `t` |
| `last-window` | `last-window!` | `t` |
| `link-window` | `link-window!` | `abdkst` |
| `list-buffers` | `list-buffers` | `fF` |
| `list-clients` | `list-clients` | `fFt` |
| `list-commands` | `list-commands`, `supports-command?`, `supports-flag?` | `F` |
| `list-keys` | `list-keys` | `N` |
| `list-panes` | `list-panes`, `marked-pane-id` | `afFst` |
| `list-sessions` | `list-sessions`, `server-running?` | `fF` |
| `list-windows` | `list-windows` | `afFt` |
| `load-buffer` | `load-buffer!` | `b` |
| `lock-client` | raw | none |
| `lock-server` | raw | none |
| `lock-session` | raw | none |
| `move-pane` | `move-pane!`, `move-floating-pane!` | `bdfhlstvXY` |
| `move-window` | `move-window!`, `renumber-windows!` | `abdkrst` |
| `new-pane` | `new-pane!` | `cdeFPtxXyY` |
| `new-session` | `new-session!` | `cdeFnPstxy` |
| `new-window` | `new-window!` | `abcdeFknPt` |
| `next-layout` | `next-layout!` | `t` |
| `next-window` | `next-window!` | `t` |
| `paste-buffer` | `paste-buffer!` | `bdprst` |
| `pipe-pane` | `pipe-pane!` | `IoOt` |
| `previous-layout` | `previous-layout!` | `t` |
| `previous-window` | `previous-window!` | `t` |
| `refresh-client` | `refresh-client!`, `control/subscribe!`, `control/unsubscribe!` | `BfSt` |
| `rename-session` | `rename-session!` | `t` |
| `rename-window` | `rename-window!` | `t` |
| `resize-pane` | `resize-pane!` | `DLRtUxyZ` |
| `resize-window` | `resize-window!` | `DLRtUxy` |
| `respawn-pane` | `respawn-pane!` | `cekt` |
| `respawn-window` | `respawn-window!` | `cekt` |
| `rotate-window` | `rotate-window!` | `DtU` |
| `run-shell` | `run-shell!` | `E` |
| `save-buffer` | `save-buffer!` | `ab` |
| `select-layout` | `select-layout!` | `t` |
| `select-pane` | `select-pane!`, `mark-pane!`, `clear-pane-mark!`, `set-pane-title!`, `set-pane-input!` | `dDeLmMRtTUZ` |
| `select-window` | `select-window!` | `t` |
| `send-keys` | `send-keys!`, `send-client-keys!` | `cHKlNRtX` |
| `send-prefix` | `send-prefix!` | `2t` |
| `server-access` | raw | none |
| `set-buffer` | `set-buffer!`, `rename-buffer!` | `abn` |
| `set-environment` | `set-environment!`, `unset-environment!` | `ghrtu` |
| `set-hook` | `set-hook!`, `unset-hook!`, `run-hook!` | `agpRtuw` |
| `set-option` | `set-option!`, `unset-option!` | `aFgopqstuw` |
| `set-window-option` | raw | none |
| `show-buffer` | `show-buffer` | `b` |
| `show-environment` | `show-environment` | `gt` |
| `show-hooks` | `show-hooks` | `gptw` |
| `show-messages` | `show-messages` | none |
| `show-options` | `show-options`, `show-option` | `Agpqstvw` |
| `show-prompt-history` | raw | none |
| `show-window-options` | raw | none |
| `source-file` | `source-file!`, `source-string!`, `command-prompt!`, `if-format!`, `if-shell!` | `Fnqtv` |
| `split-window` | `split-window!` | `bcdefFhlPtvZ` |
| `start-server` | `start-server!` | none |
| `suspend-client` | raw | none |
| `swap-pane` | `swap-pane!` | `dst` |
| `swap-window` | `swap-window!` | `dst` |
| `switch-client` | `switch-client!` | `cElnptTZ` |
| `switch-mode` | raw | none |
| `unbind-key` | `unbind-key!` | `qT` |
| `unlink-window` | `unlink-window!` | `kt` |
| `wait-for` | `wait-for!` | `LSU` |
