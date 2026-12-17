# Input and output

Examples use `tmux` for `clj-tmux.core` and `srv` for a [server map](servers.md#server-maps).

```clojure
(tmux/send-keys! srv "%0" ["ls" "Space" "-la" "Enter"])   ; key names
(tmux/send-keys! srv "%0" "SELECT 1;" {:literal? true})    ; text
(tmux/send-keys! srv "%0" "C-c")

(tmux/capture-pane srv "%0")                               ; visible screen
(tmux/capture-pane srv "%0" {:start "-" :join? true})      ; all scrollback, wrapped lines joined
(tmux/capture-pane srv "%0" {:escapes? true})              ; with colours
```

Use `send-prefix!` to forward the session's configured prefix. To inspect
scrollback without typing into the running program, enter copy mode and
send copy-mode commands. The ordinary capture still reads the underlying
screen. Capture with `:mode? true` to see the scrolled view.

```clojure
(when (tmux/supports-flag? srv "capture-pane" "-M")
  (tmux/copy-mode! srv "%0" {:page :up})
  (try
    (tmux/send-keys! srv "%0" "history-top" {:copy-mode? true})
    (tmux/capture-pane srv "%0" {:mode? true})
    (finally (tmux/send-keys! srv "%0" "cancel" {:copy-mode? true}))))
```

## Paste buffers

Use `load-buffer!` to send long or multiline text over stdin. You can
rename the buffer in place before pasting it.

```clojure
(tmux/load-buffer! srv "line one\nline two\n" {:name "draft"})
(tmux/rename-buffer! srv "draft" "msg")
(tmux/paste-buffer! srv "%0" {:name "msg" :bracketed? true :keep-lf? true :delete? true})
```

`rename-buffer!` preserves the bytes on the server and returns `nil`.
Both names are literal, nonempty strings. Use a new name without
backslashes or control characters for compatibility across tmux versions.
Renaming an existing buffer to itself leaves it unchanged.

A missing source raises `:babashka.tmux/buffer-not-found`. An occupied
destination raises `:babashka.tmux/buffer-exists` unless you pass
`{:replace? true}` as the last argument. Coordinate concurrent writers
to the same names. Another client can create a buffer between the name
check and the rename, and tmux will overwrite it.

See also `set-buffer!`, `show-buffer`, `save-buffer!`, `list-buffers`
and `delete-buffer!`.

## Client keys

`send-keys!` targets a pane. With `:literal? true` it types text such as
`"F12"`. Without that option it can send the F12 key to the program in the
pane. Neither path runs the client's root-table F12 binding.

`send-client-keys!` sends keys through an attached client's key tables.
Pass the exact `:name` from `list-clients`. The destination can be a
terminal client or a control client. This example creates an isolated
server and runs a binding on its only client.

```clojure
(require '[clj-tmux.control :as control])

(tmux/with-temp-server [srv]
  (let [{s :session-id} (tmux/new-session! srv {:name "demo" :cmd ["cat"]})]
    (control/with-connection [conn srv {:session s}]
      (let [client (:name (first (tmux/list-clients srv)))]
        (tmux/bind-key! srv "F12" ["wait-for" "-S" "received"]
                        {:table "root"})
        (tmux/send-client-keys! (control/server conn) client "F12")
        (tmux/wait-for! srv "received" {:timeout-ms 3000})
        :binding-ran))))
```

You can also pass a sequence of keys. Unbound keys may reach the client's
active pane. Use trusted keys and check the binding's effect separately.
The call returns `nil` when tmux accepts the request. The client can detach
between the check and delivery.

The wrapper checks for `send-keys -K -c` and rejects a missing or read-only
client. Those errors have types `:babashka.tmux/unsupported`,
`:babashka.tmux/client-not-found` and `:babashka.tmux/read-only-client`.
Passing `:client` to the pane API raises `:babashka.tmux/invalid-target`.
Raw tmux can silently ignore an absent client. On 3.8, bindings sent over a
different control client can expand `#{client_name}` against the sender.
The wrapper uses a separate subprocess for delivery on all versions.

## Watching a pane and delivering text

`clj-tmux.io` watches one pane and delivers text to it. Both sides are
pluggable: write your own sources, handlers and input strategies, or use the
built-in ones.

```clojure
(require '[clj-tmux.io :as io])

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
