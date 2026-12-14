(ns babashka.tmux
  "Drive tmux from babashka by running the `tmux` binary.

  Every function takes a server map as its first argument:

  - `:socket-name` runs tmux with `-L name`; `:socket-path` with `-S path`.
    `{}` is the default server.
  - `:config` is passed as `-f`. It defaults to `/dev/null` when a socket is
    given, so servers started through this library do not load the user's
    configuration. Pass `:config nil` to load the default file.
  - `:tmux` is the tmux binary (default `\"tmux\"`).
  - `:env` replaces and `:extra-env` adds to the environment of the tmux
    process. When tmux starts a server, the server inherits it.

  Targets are any tmux target string. Functions that create objects return
  their ids (`$1`, `@2`, `%3`); use these rather than names or indexes.
  `exact` builds `=name` targets.

  A failed command throws `ex-info` whose data has `:type`
  (`:babashka.tmux/no-server` or `:babashka.tmux/error`), `:cmd`, `:exit`,
  `:out` and `:err`."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [babashka.tmux.impl :as impl :refer [flag opt target-args]]
            [clojure.string :as str]))

(set! *warn-on-reflection* true)

;;;; Raw

(defn tmux!
  "Run any tmux command against `server` and return its stdout.

  `args` are strings. An argument that is exactly `\";\"` separates
  commands; other arguments ending in `;` are escaped so tmux keeps the `;`.
  With `:escape? false` the arguments are passed to tmux unchanged.

  If the first of `args` is a map, it holds options: `:in` (a string passed on
  stdin) and `:escape?` (default true)."
  [server & args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [nil args])]
    (impl/run server (if (false? (:escape? opts)) (vec args) (impl/separators args)) opts)))

(defn exact
  "A target that matches the session, window or client named `name` exactly,
  rather than by prefix or pattern."
  [name]
  (str "=" name))

(defn no-server?
  "True when `ex` is a tmux error saying no server is running."
  [ex]
  (impl/no-server? ex))

;;;; Fields

(def fields
  "The format fields the list functions request, by object. Each entry is
  `[key format kind]`. Pass `:fields` (a vector of keys) to request a subset
  and `:extra` (a map of key to format string) to add your own."
  {:session [[:id "#{session_id}" :str]
             [:name "#{session_name}" :str]
             [:windows "#{session_windows}" :int]
             [:attached "#{session_attached}" :int]
             [:created "#{session_created}" :int]
             [:path "#{session_path}" :str]
             [:group "#{session_group}" :str]]
   :window [[:id "#{window_id}" :str]
            [:index "#{window_index}" :int]
            [:name "#{window_name}" :str]
            [:active? "#{window_active}" :bool]
            [:panes "#{window_panes}" :int]
            [:width "#{window_width}" :int]
            [:height "#{window_height}" :int]
            [:layout "#{window_layout}" :str]
            [:zoomed? "#{window_zoomed_flag}" :bool]
            [:session-id "#{session_id}" :str]]
   :pane [[:id "#{pane_id}" :str]
          [:index "#{pane_index}" :int]
          [:active? "#{pane_active}" :bool]
          [:width "#{pane_width}" :int]
          [:height "#{pane_height}" :int]
          [:left "#{pane_left}" :int]
          [:top "#{pane_top}" :int]
          [:pid "#{pane_pid}" :int]
          [:tty "#{pane_tty}" :str]
          [:title "#{pane_title}" :str]
          [:current-command "#{pane_current_command}" :str]
          [:current-path "#{pane_current_path}" :str]
          [:dead? "#{pane_dead}" :bool]
          [:dead-status "#{pane_dead_status}" :int]
          [:in-mode? "#{pane_in_mode}" :bool]
          [:cursor-x "#{cursor_x}" :int]
          [:cursor-y "#{cursor_y}" :int]
          [:window-id "#{window_id}" :str]
          [:session-id "#{session_id}" :str]]
   :client [[:name "#{client_name}" :str]
            [:tty "#{client_tty}" :str]
            [:pid "#{client_pid}" :int]
            [:session "#{client_session}" :str]
            [:width "#{client_width}" :int]
            [:height "#{client_height}" :int]
            [:readonly? "#{client_readonly}" :bool]]
   :buffer [[:name "#{buffer_name}" :str]
            [:size "#{buffer_size}" :int]
            [:created "#{buffer_created}" :int]
            [:sample "#{buffer_sample}" :str]]})

(def ^:private created-fields
  [[:session-id "#{session_id}" :str]
   [:window-id "#{window_id}" :str]
   [:pane-id "#{pane_id}" :str]])

(defn- list-command
  [server object command args {only :fields extra :extra filter :filter}]
  (let [fs (impl/select-fields (fields object) only extra)
        out (try
              (impl/run server (-> [command]
                                   (into args)
                                   (into (opt "-f" filter))
                                   (into ["-F" (impl/format-string fs)])))
              (catch clojure.lang.ExceptionInfo e
                (if (impl/no-server? e) "" (throw e))))]
    (impl/parse-lines fs out)))

(defn- create-command
  "Run a creating command with `-P -F` and return the new ids."
  [server command args]
  (let [out (impl/run server (-> [command "-P" "-F" (impl/format-string created-fields)]
                                 (into args)))]
    (first (impl/parse-lines created-fields out))))

(defn- start-dir [cwd]
  (opt "-c" (some-> cwd impl/escape-start-dir)))

;;;; Formats

(defn query
  "Expand the tmux `format` string against `target` (a pane, window or
  session; nil for the server's default) and return the result as a string.
  Uses `display-message -p`. A target that no longer exists may expand every
  format to an empty string rather than fail."
  [server target format]
  (str/trim-newline
   (impl/run server (-> ["display-message" "-p"] (into (target-args target)) (conj format)))))

;;;; Server

(defn server-running?
  "True when a tmux server is running for `server`."
  [server]
  (try
    (impl/run server ["list-sessions" "-F" "#{session_id}"])
    true
    (catch clojure.lang.ExceptionInfo e
      (if (impl/no-server? e) false (throw e)))))

(defn start-server!
  "Start the server if it is not running. tmux exits a server with no
  sessions unless the `exit-empty` option is off, so this sets it off."
  [server]
  (impl/run server ["start-server" impl/sep "set-option" "-s" "exit-empty" "off"])
  nil)

(defn server-info
  "The server's pid, start time (epoch seconds), version and socket path.
  Needs at least one session."
  [server]
  (let [fs [[:pid "#{pid}" :int]
            [:start-time "#{start_time}" :int]
            [:version "#{version}" :str]
            [:socket-path "#{socket_path}" :str]]]
    (impl/parse-line fs (query server nil (impl/format-string fs)))))

(defn kill-server!
  "Kill the server. Returns true if one was running.

  tmux 3.8 leaves the socket file behind. When the socket path can be read
  first, the file is removed afterwards if it is still the same file (same
  device and inode)."
  [server]
  (let [path (or (:socket-path server)
                 (try (query server nil "#{socket_path}") (catch Exception _ nil)))
        key (some-> path impl/file-key)]
    (try
      (impl/run server ["kill-server"])
      (when (and key (= key (impl/file-key path)))
        (fs/delete-if-exists path))
      true
      (catch clojure.lang.ExceptionInfo e
        (if (impl/no-server? e) false (throw e))))))

;;;; Clients

(defn list-clients
  "Clients attached to the server, or to the session `:target`."
  ([server] (list-clients server nil))
  ([server {:keys [target] :as opts}]
   (list-command server :client "list-clients" (target-args target) opts)))

(defn detach-client!
  "Detach the client `:client`, or all clients on session `:session`."
  [server {:keys [client session all?]}]
  (impl/run server (-> ["detach-client"]
                       (into (flag "-a" all?))
                       (into (opt "-s" session))
                       (into (opt "-t" client))))
  nil)

(defn attach!
  "Attach the current terminal to `target` and block until the client
  detaches or exits. For scripts that hand the terminal to the user.
  `:read-only?` attaches read-only; `:detach-others?` detaches other clients."
  ([server target] (attach! server target nil))
  ([server target {:keys [read-only? detach-others?]}]
   (impl/check-socket-path! server)
   (let [argv (-> (impl/base-argv server)
                  (conj "attach-session")
                  (into (flag "-r" read-only?))
                  (into (flag "-d" detach-others?))
                  (into (target-args target)))]
     (:exit (apply p/shell
                   (cond-> {:continue true}
                     (:env server) (assoc :env (:env server))
                     (:extra-env server) (assoc :extra-env (:extra-env server)))
                   (mapv impl/escape-arg argv))))))

;;;; Sessions

(defn new-session!
  "Create a detached session. Returns `{:session-id :window-id :pane-id}`.

  Options:
  - `:name` session name; `:window-name` name of the first window
  - `:cwd` start directory
  - `:cmd` argv vector to run, or `:shell` a string run by `sh -c`; default
    is the `default-command` option or the user's shell
  - `:width`, `:height` initial size
  - `:env` map of environment variables for the session
  - `:group` an existing session to group the new one with (`-t`)"
  ([server] (new-session! server nil))
  ([server {:keys [name window-name cwd width height env group] :as opts}]
   (create-command server "new-session"
                   (-> ["-d"]
                       (into (opt "-s" name))
                       (into (opt "-n" window-name))
                       (into (start-dir cwd))
                       (into (opt "-x" width))
                       (into (opt "-y" height))
                       (into (impl/env-args env))
                       (into (opt "-t" group))
                       (into (impl/command-args opts))))))

(defn kill-session!
  "Kill session `target`. `:others?` kills every other session instead."
  ([server target] (kill-session! server target nil))
  ([server target {:keys [others?]}]
   (impl/run server (-> ["kill-session"] (into (flag "-a" others?)) (into (target-args target))))
   nil))

(defn has-session?
  "True when session `target` exists."
  [server target]
  (try
    (impl/run server ["has-session" "-t" target])
    true
    (catch clojure.lang.ExceptionInfo e
      (if (= 1 (:exit (ex-data e))) false (throw e)))))

(defn list-sessions
  "Sessions on the server, or `[]` when no server is running.
  Options: `:fields`, `:extra`, `:filter` (a tmux filter format)."
  ([server] (list-sessions server nil))
  ([server opts]
   (list-command server :session "list-sessions" [] opts)))

(defn rename-session! [server target new-name]
  (impl/run server ["rename-session" "-t" target new-name])
  nil)

;;;; Windows

(defn new-window!
  "Create a window. Returns `{:session-id :window-id :pane-id}`.

  Options: `:target` (session, or window index to create at), `:name`,
  `:cwd`, `:cmd` or `:shell`, `:env`, `:select?` (make it the current window;
  default false), `:after?`/`:before?` (insert next to `:target`), `:kill?`
  (replace the window at `:target`)."
  ([server] (new-window! server nil))
  ([server {:keys [target name cwd env select? after? before? kill?] :as opts}]
   (create-command server "new-window"
                   (-> []
                       (into (flag "-d" (not select?)))
                       (into (flag "-a" after?))
                       (into (flag "-b" before?))
                       (into (flag "-k" kill?))
                       (into (target-args target))
                       (into (opt "-n" name))
                       (into (start-dir cwd))
                       (into (impl/env-args env))
                       (into (impl/command-args opts))))))

(defn kill-window!
  "Kill window `target`. `:others?` kills every other window in its session."
  ([server target] (kill-window! server target nil))
  ([server target {:keys [others?]}]
   (impl/run server (-> ["kill-window"] (into (flag "-a" others?)) (into (target-args target))))
   nil))

(defn list-windows
  "Windows in session `:target`, or in all sessions with `:all?`.
  Options: `:fields`, `:extra`, `:filter`."
  ([server] (list-windows server nil))
  ([server {:keys [target all?] :as opts}]
   (list-command server :window "list-windows"
                 (-> (flag "-a" all?) (into (target-args target)))
                 opts)))

(defn rename-window! [server target new-name]
  (impl/run server ["rename-window" "-t" target new-name])
  nil)

(defn select-window!
  "Make window `target` the current window of its session."
  [server target]
  (impl/run server ["select-window" "-t" target])
  nil)

(defn move-window!
  "Move window `src` to `dst`. Options: `:after?`, `:before?`,
  `:detached?`, `:kill?` (replace a window at `dst`)."
  ([server src dst] (move-window! server src dst nil))
  ([server src dst {:keys [after? before? detached? kill?]}]
   (impl/run server (-> ["move-window"]
                        (into (flag "-a" after?))
                        (into (flag "-b" before?))
                        (into (flag "-d" detached?))
                        (into (flag "-k" kill?))
                        (into ["-s" src "-t" dst])))
   nil))

(defn renumber-windows!
  "Renumber the windows of session `target` to close gaps."
  [server target]
  (impl/run server ["move-window" "-r" "-t" target])
  nil)

(defn swap-window!
  "Swap windows `src` and `dst`. `:detached?` keeps the current window."
  ([server src dst] (swap-window! server src dst nil))
  ([server src dst {:keys [detached?]}]
   (impl/run server (-> ["swap-window"] (into (flag "-d" detached?)) (into ["-s" src "-t" dst])))
   nil))

(defn link-window!
  "Link window `src` into `dst` (a session or window index). Options:
  `:after?`, `:before?`, `:detached?`, `:kill?`."
  ([server src dst] (link-window! server src dst nil))
  ([server src dst {:keys [after? before? detached? kill?]}]
   (impl/run server (-> ["link-window"]
                        (into (flag "-a" after?))
                        (into (flag "-b" before?))
                        (into (flag "-d" detached?))
                        (into (flag "-k" kill?))
                        (into ["-s" src "-t" dst])))
   nil))

(defn unlink-window!
  "Unlink window `target`. `:kill?` kills it if this was its last link."
  ([server target] (unlink-window! server target nil))
  ([server target {:keys [kill?]}]
   (impl/run server (-> ["unlink-window"] (into (flag "-k" kill?)) (into (target-args target))))
   nil))

(defn respawn-window!
  "Restart the command in window `target`. Options: `:kill?` (kill a running
  command first), `:cwd`, `:env`, `:cmd` or `:shell`."
  ([server target] (respawn-window! server target nil))
  ([server target {:keys [kill? cwd env] :as opts}]
   (impl/run server (-> ["respawn-window"]
                        (into (flag "-k" kill?))
                        (into (start-dir cwd))
                        (into (impl/env-args env))
                        (into (target-args target))
                        (into (impl/command-args opts))))
   nil))

(defn rotate-window!
  "Rotate the panes of window `target`. `:direction` is `:up` or `:down`
  (default)."
  ([server target] (rotate-window! server target nil))
  ([server target {:keys [direction]}]
   (impl/run server (-> ["rotate-window"]
                        (into (case direction :up ["-U"] (:down nil) ["-D"]))
                        (into (target-args target))))
   nil))

(defn resize-window!
  "Resize window `target`. Options: `:width`, `:height`, or one of `:up`,
  `:down`, `:left`, `:right` with a number of cells. Setting a size sets the
  window's `window-size` option to `manual`."
  [server target {:keys [width height up down left right]}]
  (impl/run server (-> ["resize-window" "-t" target]
                       (into (opt "-x" width))
                       (into (opt "-y" height))
                       (into (cond up ["-U" up] down ["-D" down]
                                   left ["-L" left] right ["-R" right]))))
  nil)

;;;; Layout

(defn select-layout!
  "Apply `layout` to window `target`: a preset keyword (`:even-horizontal`,
  `:even-vertical`, `:main-horizontal`, `:main-vertical`, `:tiled`) or a
  layout string from a window's `:layout` field."
  [server target layout]
  (impl/run server ["select-layout" "-t" target (if (keyword? layout) (name layout) layout)])
  nil)

(defn next-layout!
  "Move window `target` to the next preset layout."
  [server target]
  (impl/run server ["next-layout" "-t" target])
  nil)

;;;; Panes

(defn split-window!
  "Split pane `target`. Returns `{:session-id :window-id :pane-id}`.

  Options:
  - `:horizontal?` put the new pane beside (default: below)
  - `:before?` put the new pane left of or above `target`
  - `:full?` span the full window height or width
  - `:size` cells or a percentage string such as `\"30%\"`
  - `:cwd`, `:env`, `:cmd` or `:shell`
  - `:select?` make the new pane active (default false)
  - `:zoom?` zoom the new pane"
  ([server target] (split-window! server target nil))
  ([server target {:keys [horizontal? before? full? size cwd env select? zoom?] :as opts}]
   (create-command server "split-window"
                   (-> []
                       (into (flag "-d" (not select?)))
                       (into (flag "-h" horizontal?))
                       (into (flag "-v" (not horizontal?)))
                       (into (flag "-b" before?))
                       (into (flag "-f" full?))
                       (into (flag "-Z" zoom?))
                       (into (opt "-l" size))
                       (into (start-dir cwd))
                       (into (impl/env-args env))
                       (into (target-args target))
                       (into (impl/command-args opts))))))

(defn kill-pane!
  "Kill pane `target`. `:others?` kills every other pane in its window."
  ([server target] (kill-pane! server target nil))
  ([server target {:keys [others?]}]
   (impl/run server (-> ["kill-pane"] (into (flag "-a" others?)) (into (target-args target))))
   nil))

(defn list-panes
  "Panes in window `:target`. With `:session? true`, all panes in the
  session `:target`; with `:all?`, all panes on the server.
  Options: `:fields`, `:extra`, `:filter`."
  ([server] (list-panes server nil))
  ([server {:keys [target session? all?] :as opts}]
   (list-command server :pane "list-panes"
                 (-> (flag "-a" all?) (into (flag "-s" session?)) (into (target-args target)))
                 opts)))

(defn pane
  "The fields of one pane, as `list-panes` returns them, or nil when it does
  not exist."
  ([server target] (pane server target nil))
  ([server target opts]
   ;; tmux expands formats on a gone target to empty strings, so the pane id
   ;; is always requested and an empty one means the pane does not exist.
   (let [fs (into [[::id "#{pane_id}" :str]]
                  (impl/select-fields (fields :pane) (:fields opts) (:extra opts)))]
     (try
       (let [m (impl/parse-line fs (query server target (impl/format-string fs)))]
         (when (::id m) (dissoc m ::id)))
       (catch clojure.lang.ExceptionInfo e
         (if (#{:babashka.tmux/no-server :babashka.tmux/error} (:type (ex-data e)))
           nil
           (throw e)))))))

(defn select-pane!
  "Make pane `target` the active pane of its window."
  [server target]
  (impl/run server ["select-pane" "-t" target])
  nil)

(defn set-pane-title!
  "Set the title of pane `target`."
  [server target title]
  (impl/run server ["select-pane" "-T" title "-t" target])
  nil)

(defn set-pane-input!
  "Enable or disable input to pane `target`. While disabled, keys sent to
  the pane are discarded."
  [server target enabled?]
  (impl/run server ["select-pane" (if enabled? "-e" "-d") "-t" target])
  nil)

(defn swap-pane!
  "Swap panes `src` and `dst`. `:detached?` keeps the active pane."
  ([server src dst] (swap-pane! server src dst nil))
  ([server src dst {:keys [detached?]}]
   (impl/run server (-> ["swap-pane"] (into (flag "-d" detached?)) (into ["-s" src "-t" dst])))
   nil))

(defn- join-args [src dst {:keys [horizontal? before? detached? full? size]}]
  (-> []
      (into (flag "-h" horizontal?))
      (into (flag "-v" (not horizontal?)))
      (into (flag "-b" before?))
      (into (flag "-d" detached?))
      (into (flag "-f" full?))
      (into (opt "-l" size))
      (into ["-s" src "-t" dst])))

(defn join-pane!
  "Move pane `src` into the window of pane `dst`, splitting `dst`.
  Options as `split-window!`: `:horizontal?`, `:before?`, `:full?`, `:size`,
  plus `:detached?`."
  ([server src dst] (join-pane! server src dst nil))
  ([server src dst opts]
   (impl/run server (into ["join-pane"] (join-args src dst opts)))
   nil))

(defn move-pane!
  "Like `join-pane!`, but `src` may also be moved within its own window."
  ([server src dst] (move-pane! server src dst nil))
  ([server src dst opts]
   (impl/run server (into ["move-pane"] (join-args src dst opts)))
   nil))

(defn break-pane!
  "Move pane `src` into a new window. Returns `{:session-id :window-id
  :pane-id}`. Options: `:target` (session or window index for the new
  window), `:name`, `:detached?`, `:after?`, `:before?`."
  ([server src] (break-pane! server src nil))
  ([server src {:keys [target name detached? after? before?]}]
   (create-command server "break-pane"
                   (-> []
                       (into (flag "-d" detached?))
                       (into (flag "-a" after?))
                       (into (flag "-b" before?))
                       (into (opt "-n" name))
                       (into ["-s" src])
                       (into (target-args target))))))

(defn resize-pane!
  "Resize pane `target`. Options: `:width`, `:height`, or one of `:up`,
  `:down`, `:left`, `:right` with a number of cells. `:zoom?` toggles zoom."
  [server target {:keys [width height up down left right zoom?]}]
  (impl/run server (-> ["resize-pane" "-t" target]
                       (into (flag "-Z" zoom?))
                       (into (opt "-x" width))
                       (into (opt "-y" height))
                       (into (cond up ["-U" up] down ["-D" down]
                                   left ["-L" left] right ["-R" right]))))
  nil)

(defn respawn-pane!
  "Restart the command in pane `target`. Options: `:kill?` (kill a running
  command first), `:cwd`, `:env`, `:cmd` or `:shell`."
  ([server target] (respawn-pane! server target nil))
  ([server target {:keys [kill? cwd env] :as opts}]
   (impl/run server (-> ["respawn-pane"]
                        (into (flag "-k" kill?))
                        (into (start-dir cwd))
                        (into (impl/env-args env))
                        (into (target-args target))
                        (into (impl/command-args opts))))
   nil))

(defn pipe-pane!
  "Pipe pane `target` to a command run by `sh -c`, given as `:shell` (a
  string) or `:cmd` (an argv vector, shell-quoted). Without a command, stop
  piping. Options: `:output?` (pane output to the command; the default when
  neither is set), `:input?` (command output to the pane), `:toggle?` (only
  open a pipe if none is open)."
  ([server target] (pipe-pane! server target nil))
  ([server target {:keys [shell cmd output? input? toggle?]}]
   (let [command (cond shell shell
                       (seq cmd) (str/join " " (map impl/shell-quote cmd)))]
     (impl/run server (-> ["pipe-pane"]
                          (into (flag "-O" output?))
                          (into (flag "-I" input?))
                          (into (flag "-o" toggle?))
                          (into (target-args target))
                          (into (when command [command]))))
     nil)))

(defn clear-history!
  "Remove the scrollback of pane `target`."
  [server target]
  (impl/run server ["clear-history" "-t" target])
  nil)

(defn pane-identity
  "What identifies pane `target` across server restarts, when tmux reuses
  pane ids: `{:pane-id :server-pid :server-start-time}`."
  [server target]
  (let [fs [[:pane-id "#{pane_id}" :str]
            [:server-pid "#{pid}" :int]
            [:server-start-time "#{start_time}" :int]]]
    (impl/parse-line fs (query server target (impl/format-string fs)))))

(defn same-pane?
  "True when `identity` (from `pane-identity`) still names a live pane on
  `server`."
  [server identity]
  (try
    (= identity (pane-identity server (:pane-id identity)))
    (catch clojure.lang.ExceptionInfo _ false)))

;;;; Input and output

(defn send-keys!
  "Send `keys` (a string or a seq of strings) to pane `target`.

  Without options each string is a tmux key name or text, so `\"Enter\"` and
  `\"C-c\"` are keys. Options:
  - `:literal?` send the strings as text (`-l`)
  - `:hex?` the strings are hex byte values (`-H`)
  - `:repeat` repeat count (`-N`)
  - `:copy-mode?` the strings are copy-mode commands (`-X`)
  - `:reset?` reset the terminal state first (`-R`)

  Text sent this way is in argv. For long or multiline text, use
  `load-buffer!` and `paste-buffer!`."
  ([server target keys] (send-keys! server target keys nil))
  ([server target keys {:keys [literal? hex? repeat copy-mode? reset?]}]
   (impl/run server (-> ["send-keys"]
                        (into (flag "-l" literal?))
                        (into (flag "-H" hex?))
                        (into (flag "-X" copy-mode?))
                        (into (flag "-R" reset?))
                        (into (opt "-N" repeat))
                        (into (target-args target))
                        (into (if (string? keys) [keys] keys))))
   nil))

(defn capture-pane
  "The contents of pane `target` as a string.

  Options:
  - `:start`, `:end` line numbers; 0 is the first visible line, negative
    numbers are scrollback, `\"-\"` is the start of scrollback (for `:start`)
    or the end of the visible screen (for `:end`)
  - `:escapes?` include escape sequences for text and background attributes
  - `:join?` join wrapped lines
  - `:alternate?` capture the alternate screen
  - `:trailing-spaces?` keep trailing spaces"
  ([server target] (capture-pane server target nil))
  ([server target {:keys [start end escapes? join? alternate? trailing-spaces?]}]
   (impl/run server (-> ["capture-pane" "-p"]
                        (into (flag "-e" escapes?))
                        (into (flag "-J" join?))
                        (into (flag "-a" alternate?))
                        (into (flag "-N" trailing-spaces?))
                        (into (opt "-S" start))
                        (into (opt "-E" end))
                        (into (target-args target))))))

;;;; Buffers

(defn load-buffer!
  "Load `data` (a string) into a paste buffer over stdin, so it never appears
  in argv. `:name` names the buffer; otherwise tmux picks a name."
  ([server data] (load-buffer! server data nil))
  ([server data {:keys [name]}]
   (impl/run server (-> ["load-buffer"] (into (opt "-b" name)) (conj "-")) {:in data})
   nil))

(defn set-buffer!
  "Set a paste buffer to `data`. The data is passed in argv; prefer
  `load-buffer!` for anything long or sensitive. Options: `:name`,
  `:append?`."
  ([server data] (set-buffer! server data nil))
  ([server data {:keys [name append?]}]
   (impl/run server (-> ["set-buffer"] (into (flag "-a" append?)) (into (opt "-b" name)) (conj data)))
   nil))

(defn show-buffer
  "The contents of buffer `:name`, or of the most recent buffer."
  ([server] (show-buffer server nil))
  ([server {:keys [name]}]
   (impl/run server (into ["show-buffer"] (opt "-b" name)))))

(defn save-buffer!
  "Write buffer `:name` (or the most recent) to `path`. `:append?` appends."
  ([server path] (save-buffer! server path nil))
  ([server path {:keys [name append?]}]
   (impl/run server (-> ["save-buffer"] (into (flag "-a" append?)) (into (opt "-b" name)) (conj (str path))))
   nil))

(defn list-buffers
  "Paste buffers. Options: `:fields`, `:extra`, `:filter`."
  ([server] (list-buffers server nil))
  ([server opts]
   (list-command server :buffer "list-buffers" [] opts)))

(defn delete-buffer!
  "Delete buffer `:name`, or the most recent buffer."
  ([server] (delete-buffer! server nil))
  ([server {:keys [name]}]
   (impl/run server (into ["delete-buffer"] (opt "-b" name)))
   nil))

(defn paste-buffer!
  "Paste buffer `:name` (or the most recent) into pane `target`.

  Options:
  - `:bracketed?` wrap in bracketed paste sequences, when the program in the
    pane asked for them (`-p`)
  - `:keep-lf?` send LF as LF instead of replacing it with CR (`-r`)
  - `:delete?` delete the buffer after pasting (`-d`)
  - `:separator` replace line endings with this string (`-s`)"
  ([server target] (paste-buffer! server target nil))
  ([server target {:keys [name bracketed? keep-lf? delete? separator]}]
   (impl/run server (-> ["paste-buffer"]
                        (into (flag "-p" bracketed?))
                        (into (flag "-r" keep-lf?))
                        (into (flag "-d" delete?))
                        (into (opt "-s" separator))
                        (into (opt "-b" name))
                        (into (target-args target))))
   nil))

;;;; Options

(defn- scope-args [scope]
  (case scope
    (nil :session) []
    :server ["-s"]
    :global ["-g"]
    :window ["-w"]
    :global-window ["-g" "-w"]
    :pane ["-p"]
    (throw (ex-info (str "Unknown option scope: " scope)
                    {:scope scope
                     :scopes #{:server :global :session :window :global-window :pane}}))))

(defn set-option!
  "Set `option` to `value`.

  Options:
  - `:scope` one of `:server`, `:global` (global session options),
    `:session` (default), `:window`, `:global-window`, `:pane`
  - `:target` the session, window or pane
  - `:append?` append to the current value
  - `:only-if-unset?` leave an option that is already set
  - `:format?` expand `value` as a format first

  User options start with `@` and take any value."
  ([server option value] (set-option! server option value nil))
  ([server option value {:keys [scope target append? only-if-unset? format?]}]
   (impl/run server (-> ["set-option"]
                        (into (scope-args scope))
                        (into (flag "-a" append?))
                        ;; -o fails with "already set" unless -q is given.
                        (into (if only-if-unset? ["-o" "-q"] []))
                        (into (flag "-F" format?))
                        (into (target-args target))
                        (into [(name option) (str value)])))
   nil))

(defn unset-option!
  "Unset `option`, so it inherits again. Options: `:scope`, `:target`."
  ([server option] (unset-option! server option nil))
  ([server option {:keys [scope target]}]
   (impl/run server (-> ["set-option" "-u"]
                        (into (scope-args scope))
                        (into (target-args target))
                        (conj (name option))))
   nil))

(defn show-options
  "Options as a sorted map of name to value. Options: `:scope`, `:target`,
  `:inherited?` (include inherited values)."
  ([server] (show-options server nil))
  ([server {:keys [scope target inherited?]}]
   (impl/parse-options
    (impl/run server (-> ["show-options"]
                         (into (scope-args scope))
                         (into (flag "-A" inherited?))
                         (into (target-args target)))))))

(defn show-option
  "The value of one option, or nil when it is not set. Options: `:scope`,
  `:target`, `:inherited?`."
  ([server option] (show-option server option nil))
  ([server option {:keys [scope target inherited?]}]
   (let [out (impl/run server (-> ["show-options" "-q" "-v"]
                                  (into (scope-args scope))
                                  (into (flag "-A" inherited?))
                                  (into (target-args target))
                                  (conj (name option))))]
     (when-not (= "" out)
       (str/trim-newline out)))))

;;;; Environment

(defn set-environment!
  "Set environment variable `var` to `value` for new processes. Options:
  `:global?` (the global environment), `:target` (a session), `:hidden?`
  (not passed to processes, only usable in formats)."
  ([server var value] (set-environment! server var value nil))
  ([server var value {:keys [global? target hidden?]}]
   (impl/run server (-> ["set-environment"]
                        (into (flag "-g" global?))
                        (into (flag "-h" hidden?))
                        (into (target-args target))
                        (into [(name var) (str value)])))
   nil))

(defn unset-environment!
  "Remove `var`. With `:remove?`, mark it to be removed from the
  environment of new processes instead (`-r`). Options: `:global?`,
  `:target`."
  ([server var] (unset-environment! server var nil))
  ([server var {:keys [global? target remove?]}]
   (impl/run server (-> ["set-environment"]
                        (into (if remove? ["-r"] ["-u"]))
                        (into (flag "-g" global?))
                        (into (target-args target))
                        (conj (name var))))
   nil))

(defn show-environment
  "The environment as a sorted map. Variables marked for removal map to nil.
  Options: `:global?`, `:target`."
  ([server] (show-environment server nil))
  ([server {:keys [global? target]}]
   (impl/parse-environment
    (impl/run server (-> ["show-environment"]
                         (into (flag "-g" global?))
                         (into (target-args target)))))))

;;;; Hooks

(defn- hook-scope-args [scope]
  (case scope
    (nil :session) []
    :global ["-g"]
    :window ["-w"]
    :global-window ["-g" "-w"]
    :pane ["-p"]
    (throw (ex-info (str "Unknown hook scope: " scope)
                    {:scope scope
                     :scopes #{:global :session :window :global-window :pane}}))))

(defn set-hook!
  "Set `hook` to run `command`, a tmux command string. Options: `:target`,
  `:append?` (add to the hook's commands), and `:scope`: `:global`,
  `:session` (default), `:window`, `:global-window`, `:pane`.

  Hooks are stored with the options of the object they fire for. A global
  window or pane hook such as `pane-died` set with `:global` is stored as a
  global window hook, so `show-hooks` finds it with `:global-window`."
  ([server hook command] (set-hook! server hook command nil))
  ([server hook command {:keys [scope target append?]}]
   (impl/run server (-> ["set-hook"]
                        (into (hook-scope-args scope))
                        (into (flag "-a" append?))
                        (into (target-args target))
                        (into [(name hook) command])))
   nil))

(defn unset-hook!
  "Unset `hook`. Options: `:scope`, `:target`."
  ([server hook] (unset-hook! server hook nil))
  ([server hook {:keys [scope target]}]
   (impl/run server (-> ["set-hook" "-u"]
                        (into (hook-scope-args scope))
                        (into (target-args target))
                        (conj (name hook))))
   nil))

(defn run-hook!
  "Run the commands of `hook` now. Options: `:scope`, `:target`."
  ([server hook] (run-hook! server hook nil))
  ([server hook {:keys [scope target]}]
   (impl/run server (-> ["set-hook" "-R"]
                        (into (hook-scope-args scope))
                        (into (target-args target))
                        (conj (name hook))))
   nil))

(defn show-hooks
  "Hooks that have commands, as a sorted map of `hook[index]` to command.
  Options: `:scope`, `:target`."
  ([server] (show-hooks server nil))
  ([server {:keys [scope target]}]
   (into (sorted-map)
         (remove (comp nil? val))
         (impl/parse-options
          (impl/run server (-> ["show-hooks"]
                               (into (hook-scope-args scope))
                               (into (target-args target))))))))

;;;; Channels

(defn wait-for!
  "tmux channels. With no options, block until `channel` is signalled.
  `:signal?` wakes the waiters; `:lock?` blocks until the channel's lock is
  free and takes it; `:unlock?` releases it."
  ([server channel] (wait-for! server channel nil))
  ([server channel {:keys [signal? lock? unlock?]}]
   (impl/run server (-> ["wait-for"]
                        (into (flag "-S" signal?))
                        (into (flag "-L" lock?))
                        (into (flag "-U" unlock?))
                        (conj channel)))
   nil))
