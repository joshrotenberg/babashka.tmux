# babashka.tmux

Drive [tmux](https://github.com/tmux/tmux) from babashka: create sessions,
windows and panes, send input, capture output, and manage buffers, options,
environment and hooks.

The library runs the `tmux` binary with an argument vector for each call.
Nothing goes through a shell. It covers tmux itself and knows nothing about
the programs running in panes.

Experimental. The API is not stable.

## Install

Use the current Git coordinate below on both Babashka and JVM Clojure.
The [naming proposal and compatibility checks](NAMING.md) cover a possible
future change. Existing callers need no migration.

```clojure
;; bb.edn
{:deps {io.github.joshrotenberg/babashka.tmux
        {:git/url "https://github.com/joshrotenberg/babashka.tmux"
         :git/sha "<sha>"}}}
```

Requires tmux on `PATH` (tested with 3.6 and 3.8). Works on the JVM too, with
`babashka/process` and `babashka/fs` from `deps.edn`.

## Quick start

```clojure
(require '[babashka.tmux :as tmux])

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

Every function takes a server map first.

| Key | Meaning |
|---|---|
| `:socket-name` | `tmux -L name` |
| `:socket-path` | `tmux -S path` |
| `:config` | `tmux -f file`. Defaults to `/dev/null` when a socket is given, so the user's configuration and plugins are not loaded. `:config nil` loads the default file. |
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

## Targets and ids

Functions that create objects return their ids: `$` sessions, `@` windows,
`%` panes. Prefer them to names and indexes. Any tmux target string works.
`exact` builds `=name`, which matches a name exactly instead of by prefix:

```clojure
(tmux/has-session? srv (tmux/exact "work"))
```

tmux reuses pane ids after a server restart. `pane-identity` adds the
server's pid and start time, and `same-pane?` checks it:

```clojure
(def id (tmux/pane-identity srv "%0"))
(tmux/same-pane? srv id) ;=> false once the server has restarted
```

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
argument through `sh -c`.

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

Also: `kill-session!`, `rename-session!`, `kill-window!`, `rename-window!`,
`select-window!`, `move-window!`, `renumber-windows!`, `swap-window!`,
`link-window!`, `unlink-window!`, `respawn-window!`, `rotate-window!`,
`resize-window!`, `select-layout!`, `next-layout!`, `kill-pane!`,
`select-pane!`, `set-pane-title!`, `set-pane-input!`, `swap-pane!`,
`join-pane!`, `move-pane!`, `break-pane!`, `resize-pane!`, `respawn-pane!`,
`pipe-pane!`, `clear-history!`.

## Input and output

```clojure
(tmux/send-keys! srv "%0" ["ls" "Space" "-la" "Enter"])   ; key names
(tmux/send-keys! srv "%0" "SELECT 1;" {:literal? true})    ; text
(tmux/send-keys! srv "%0" "C-c")

(tmux/capture-pane srv "%0")                               ; visible screen
(tmux/capture-pane srv "%0" {:start "-" :join? true})      ; all scrollback, wrapped lines joined
(tmux/capture-pane srv "%0" {:escapes? true})              ; with colours
```

Long or multiline text goes through a buffer, over stdin rather than argv:

```clojure
(tmux/load-buffer! srv "line one\nline two\n" {:name "msg"})
(tmux/paste-buffer! srv "%0" {:name "msg" :bracketed? true :keep-lf? true :delete? true})
```

Also: `set-buffer!`, `show-buffer`, `save-buffer!`, `list-buffers`,
`delete-buffer!`.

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

## Formats, channels and raw commands

```clojure
(tmux/query srv "%0" "#{pane_current_path} #{pane_pid}")

(tmux/wait-for! srv "built")                  ; blocks until signalled
(tmux/wait-for! srv "built" {:signal? true})

(tmux/tmux! srv "display-message" "-p" "a" ";" "display-message" "-p" "b")
;;=> "a\nb\n"
```

`tmux!` runs any command. A `";"` argument separates commands.

## Pane input and output

`babashka.tmux.io` watches one pane and delivers text to it. Both sides are
pluggable: write your own sources, handlers and input strategies, or use the
built-in ones.

```clojure
(require '[babashka.tmux.io :as io])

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

`babashka.tmux.control` is a tmux control mode client (`tmux -C`): one
persistent connection, attached to a session, that runs commands and reports
notifications as they happen.

```clojure
(require '[babashka.tmux.control :as control])

(def conn (control/connect srv {:session "$0"}))

(control/command! conn ["display-message" "-p" "#{session_name}"])
;;=> "work\n"

;; run the babashka.tmux API over the connection
(def srv* (control/server conn))
(tmux/list-panes srv* {:all? true})

(control/add-listener! conn :log prn)
;; {:type :output, :pane "%0", :text "hello\r\n"}
;; {:type :window-add, :args ["@3"], :line "%window-add @3"}

(control/close! conn)
```

- A command over the connection takes well under a millisecond. Running
  `tmux` as a subprocess takes a few milliseconds per call (100 queries:
  about 4 ms against about 400 ms in the tests on macOS).
- The client attaches with `ignore-size`, so it never resizes windows.
- With `(control/server conn)`, calls that need stdin (`load-buffer!`), have
  an argument containing LF, CR or NUL, or are `kill-server!` or
  `show-buffer` run as a subprocess. Everything else uses the connection.
- `%output` only reaches clients attached to the pane's session, so use one
  connection per session.
- `output-source` is a `babashka.tmux.io` source that streams `:output` for
  a pane without polling.
- When the connection ends, pending commands fail, listeners get `{:type
  :exit}`, and `open?` returns false.

## Errors

A failed command throws `ex-info`:

```clojure
{:type :babashka.tmux/error   ; or :babashka.tmux/no-server
 :cmd ["tmux" "-u" "-L" "demo" "-f" "/dev/null" "capture-pane" "-p" "-t" "%9"]
 :exit 1
 :out ""
 :err "can't find pane: %9\n"}
```

`no-server?` tests for `:babashka.tmux/no-server`. List functions return
`[]` and predicates return false when no server is running.

## argv handling

These are handled for every call:

- tmux reads an argument ending in `;` as a command separator. Such
  arguments get a backslash before the final `;`, which tmux removes. A
  value that is only `;` is data, except in `tmux!` and
  `control/command!`, where a `";"` argument separates commands.
- tmux is run with `-u`. Without it, when the environment names no UTF-8
  locale, tmux replaces non-ASCII characters and tabs in its output with `_`.
- tmux expands formats in start directories, so `#` in `:cwd` is doubled.
- A one-item `:cmd` is shell-quoted (see above).
- `load-buffer!` passes text on stdin.

## Development

```sh
bb test
clj-kondo --lint src test
```

Tests start private tmux servers on random sockets with an empty config, and
never touch the default server.

## License

MIT
