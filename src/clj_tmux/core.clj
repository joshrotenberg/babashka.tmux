(ns clj-tmux.core
  "Drive tmux from Babashka and JVM Clojure by running the `tmux` binary.

  Commands take a server map as their first argument:

  - `:socket-name` runs tmux with `-L name`; `:socket-path` with `-S path`.
    `{}` is the default server.
  - `:config` is passed as `-f`. It defaults to `/dev/null` when a socket is
    given, so servers started through this library do not load the user's
    configuration. Pass `:config nil` to load the default file.
  - `:tmux` is the tmux binary (default `\"tmux\"`).
  - `:timeout-ms` limits the wait for a command response.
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
            [clj-tmux.impl :as impl :refer [flag opt target-args]]
            [clj-tmux.impl.batch :as batch]
            [clj-tmux.impl.lifecycle :as lifecycle]
            [clj-tmux.impl.menu :as menu]
            [clj-tmux.impl.scope :as scope]
            [clj-tmux.impl.snapshot :as snapshot]
            [clojure.string :as str]))

(set! *warn-on-reflection* true)

;;;; Raw

(defn tmux!
  "Run any tmux command against `server` and return its stdout.

  `args` are strings. An argument that is exactly `\";\"` separates
  commands; other arguments ending in `;` are escaped so tmux keeps the `;`.
  With `:escape? false` the arguments are passed to tmux unchanged.

  If the first of `args` is a map, it holds options: `:in` (a string passed on
  stdin), `:timeout-ms` (overrides the server default) and `:escape?` (default true)."
  [server & args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [nil args])]
    (impl/run server (if (false? (:escape? opts)) (vec args) (impl/separators args)) opts)))

(defn batch!
  "Run a finite sequence of command vectors in order. Each vector contains
  string arguments and may start with an options map (:in, :timeout-ms).
  A semicolon is always data. Returns a vector of {:index i :out stdout}.

  Validates all vectors before sending. On failure, ex-data includes the
  zero-based :index, :completed results, :unsent indexes and :status
  (:not-sent, :failed or :indeterminate). Stops without retry or rollback.
  Other callers may interleave commands."
  [server commands]
  (batch/run server commands))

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
  {:command [[:name "#{command_list_name}" :str]
             [:alias "#{command_list_alias}" :str]
             [:usage "#{command_list_usage}" :str]]
   :session [[:id "#{session_id}" :str]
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
          [:floating? "#{pane_floating_flag}" :bool]
          [:marked? "#{pane_marked}" :bool]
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
  (let [spec (impl/record-format (impl/select-fields (fields object) only extra))
        out (try
              (impl/run server (-> [command]
                                   (into args)
                                   (into (opt "-f" filter))
                                   (into ["-F" (:format spec)])))
              (catch clojure.lang.ExceptionInfo e
                (if (impl/no-server? e) "" (throw e))))]
    (impl/parse-records spec out)))

(defn- create-command
  "Run a creating command with `-P -F` and return the new ids."
  [server command args]
  (let [spec (impl/record-format created-fields)
        out (impl/run server (into [command "-P" "-F" (:format spec)] args))]
    (impl/parse-record spec out)))

(defn- start-dir [cwd]
  (opt "-c" (impl/format-arg cwd)))

;;;; Formats

(defn fmt
  "Request tmux format expansion for a session or window name on creation
  or rename, a pane title, a start directory, a save-buffer! path,
  a display-message! message, a menu title or label, a popup title,
  or an if-format! condition.
  Use only trusted expressions. A tmux format can run shell commands."
  [expression]
  (when-not (string? expression)
    (throw (ex-info "Expected a tmux format string" {:type :babashka.tmux/invalid-argument})))
  (impl/->Format expression))

(defn- query-output [server target format]
  (impl/run server (-> ["display-message" "-p"] (into (target-args target)) (conj "--" format))))

(defn- query-record [server target fields]
  (let [spec (impl/record-format fields)]
    (impl/parse-record spec (query-output server target (:format spec)))))

(defn query
  "Expand the tmux `format` string against `target` (a pane, window or
  session; nil for the server's default) and return the result as a string.
  Uses `display-message -p`. A target that no longer exists may expand every
  format to an empty string rather than fail."
  [server target format]
  (str/trim-newline (query-output server target format)))

(defn- lookup [server object target {only :fields extra :extra}]
  ;; Include the id even for a projection. display-message may succeed with
  ;; empty fields when the target has disappeared.
  (let [spec (fields object)
        id-format (some (fn [[k fmt]] (when (= k :id) fmt)) spec)
        fs (into [[::id id-format :str]]
                 (impl/select-fields spec only extra))]
    (try
      (let [m (query-record server target fs)]
        (when (::id m) (dissoc m ::id)))
      (catch clojure.lang.ExceptionInfo e
        (when-not (or (impl/no-server? e)
                      (re-find #"^can't find (session|window|pane):" (str (:err (ex-data e)))))
          (throw e))))))

;;;; Server

(defn list-commands
  "Available tmux commands as maps of `:name`, `:alias` and `:usage`.
  Some versions also list commands without a running server."
  [server]
  (list-command server :command "list-commands" [] nil))

(defn- command-info [server command]
  (let [cmd (name command)]
    (some #(when (or (= cmd (:name %)) (= cmd (:alias %))) %) (list-commands server))))

(defn supports-command?
  "True if tmux lists this command name or alias."
  [server command]
  (boolean (command-info server command)))

(defn- usage-flag? [usage flag]
  (boolean (some #(str/includes? (second %) (subs flag 1))
                 (re-seq #"(?:^|[\[| ])-([a-zA-Z0-9]+)" (or usage "")))))

(defn supports-flag?
  "True if the command usage advertises a short flag, e.g. \"-M\".
  Checks both grouped flags and flags that take a value."
  [server command flag]
  (when-not (and (string? flag) (re-matches #"-[a-zA-Z0-9]" flag))
    (throw (ex-info "Expected a single tmux flag" {:type :babashka.tmux/invalid-argument :flag flag})))
  (usage-flag? (:usage (command-info server command)) flag))

(defn- require-flags! [server command flags]
  (let [usage (:usage (command-info server command))]
    (doseq [flag flags]
      (when-not (usage-flag? usage flag)
        (throw (ex-info (str "tmux does not advertise " command " " flag)
                        {:type :babashka.tmux/unsupported :command command :flag flag}))))))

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

(defmacro with-temp-server
  "Bind a new private tmux server for the body, then stop that server and
  its sessions. Returns the body's value. Use [srv] or [srv opts], where
  opts may set :tmux and :config (default /dev/null)."
  [bindings & body]
  (when-not (and (vector? bindings) (<= 1 (count bindings) 2))
    (throw (IllegalArgumentException. "Expected [server] or [server opts]")))
  `(scope/call-with-temp-server ~(get bindings 1 {}) (fn [~(first bindings)] ~@body)))

(defn server-info
  "The server's pid, start time (epoch seconds), version and socket path."
  [server]
  (let [fs [[:pid "#{pid}" :int]
            [:start-time "#{start_time}" :int]
            [:version "#{version}" :str]
            [:socket-path "#{socket_path}" :str]]]
    (query-record server nil fs)))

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

(defn- attached-client [server client]
  ;; Both display-message -c and send-keys -K -c can silently accept
  ;; missing destinations. Never let an empty target select a default.
  (when-not (and (string? client) (not (str/blank? client)))
    (throw (ex-info "Expected an attached client name" {:type :babashka.tmux/invalid-target})))
  (impl/checked-argv [client])
  (or (some #(when (= client (:name %)) %)
            (list-clients server {:fields [:name :pid :tty :readonly?]
                                  :extra {:session-id "#{session_id}"
                                          :pane-id "#{pane_id}"
                                          :control-mode "#{client_control_mode}"}}))
      (throw (ex-info "Client is not attached" {:type :babashka.tmux/client-not-found :client client}))))

(defn- check-sender! [server]
  (when (and (:control server) (= "1" (query server nil "#{client_readonly}")))
    (throw (ex-info "Sending client is read-only" {:type :babashka.tmux/read-only-client}))))

(defn display-message!
  "Display a string on an attached client by exact name. Pass a trusted
  fmt to expand formats and time in the destination session. Control
  recipients receive a :message notification. Terminal options are
  :delay-ms (zero waits for a key), :ignore-keys? and :no-freeze?.
  Returns nil on acceptance. A detach can race the destination check."
  ([server client message] (display-message! server client message nil))
  ([server client message {:keys [delay-ms ignore-keys? no-freeze?]}]
   (when-not (or (string? message) (impl/format-expression? message))
     (throw (ex-info "Expected a message string or fmt" {:type :babashka.tmux/invalid-argument})))
   (when (and (some? delay-ms) (not (and (integer? delay-ms) (<= 0 delay-ms Integer/MAX_VALUE))))
     (throw (ex-info "Expected a nonnegative delay in milliseconds" {:type :babashka.tmux/invalid-argument})))
   (let [literal? (string? message)
         text (if literal? message (:expression message))
         _ (impl/checked-argv [text])
         {:keys [session-id control-mode]} (attached-client server client)
         control? (= "1" control-mode)
         terminal-flags (cond-> [] ignore-keys? (conj "-N") no-freeze? (conj "-C"))
         switches (cond-> terminal-flags literal? (conj "-l"))]
     (when (and control? (or (some? delay-ms) (seq terminal-flags)))
       (throw (ex-info "Display options require a terminal client"
                       {:type :babashka.tmux/invalid-target :client client})))
     (require-flags! server "display-message"
                     (cond-> (into ["-c" "-t"] switches) (some? delay-ms) (conj "-d")))
     (check-sender! server)
     ;; A control client sending to itself gets %message inside the
     ;; command reply. A separate sender keeps it on the notification path.
     (impl/run (if control? (dissoc server :control) server)
               (-> ["display-message" "-c" client "-t" (str session-id ":")]
                   (into switches)
                   (into (opt "-d" delay-ms))
                   (conj "--" text)))
     nil)))

(defn- interactive-terminal [server client]
  (let [{:keys [tty readonly? control-mode] :as dest} (attached-client server client)]
    (when (or (= "1" control-mode) (str/blank? tty))
      (throw (ex-info "Expected a terminal client" {:type :babashka.tmux/invalid-target :client client})))
    (when readonly?
      (throw (ex-info "Client is read-only" {:type :babashka.tmux/read-only-client :client client})))
    (check-sender! server)
    dest))

(defn- prompt-text [s label?]
  (when-not (and (string? s) (or (not label?) (seq s)) (not (re-find #"\p{Cc}" s)))
    (throw (ex-info "Expected single-line prompt text" {:type :babashka.tmux/invalid-argument})))
  ;; tmux splits on commas before expanding time and formats. The label
  ;; then goes through a second pass for status line styles.
  (str/escape s {\, "#{a:44}" \% "#{a:37}" \# (if label? "#{a:35}#{a:35}" "#{a:35}")}))

(defn- prompt-response [server client pid script]
  ;; Before 3.8 a detach can leave command-prompt waiting indefinitely.
  ;; Check the original terminal process while the sender is blocked.
  (let [sender (future (impl/run server ["source-file" "-"] {:in script}))]
    (try
      (loop []
        (let [out (deref sender 1000 ::waiting)]
          (if (= ::waiting out)
            (when (some #(and (= client (:name %)) (= pid (:pid %)))
                        (list-clients server {:fields [:name :pid]}))
              (recur))
            ;; A submitted empty string prints a newline. Escape prints nothing.
            (when (seq out) (subs out 0 (dec (count out)))))))
      (finally (future-cancel sender)))))

(defn command-prompt!
  "Ask for one line on a writable terminal by exact client name. The label
  and optional :initial value are literal strings. Returns a future for
  the submitted text (possibly empty), or nil inside the future if no
  answer was submitted. tmux may save answers in prompt history."
  ([server client label] (command-prompt! server client label nil))
  ([server client label {:keys [initial] :or {initial ""}}]
   (let [label (prompt-text label true)
         initial (prompt-text initial false)
         {:keys [pid]} (interactive-terminal server client)
         ;; Parse the command block before tmux substitutes the answer.
         ;; No submitted text is parsed as a command or expanded as a format.
         script (str (impl/command-line ["command-prompt" "-t" client "-p" label "-I" initial])
                     " { display-message -p -l -- '%1' }\n")]
     (require-flags! server "command-prompt" ["-t" "-p" "-I"])
     (require-flags! server "display-message" ["-p" "-l"])
     (future (prompt-response (dissoc server :control) client pid script)))))

(defn display-menu!
  "Show a menu on an attached writable terminal by exact client name.
  Each item is :separator or a map with :label, optional :key and a
  :command vector of strings for one trusted tmux command. Labels and
  optional :title are literal strings unless wrapped in fmt.

  Returns a future for the display command. Check the selected action
  separately.
  Dereferencing yields nil on success or throws on failure. tmux 3.5a
  and 3.7c wait for dismissal, 3.8 returns immediately. A separate
  process keeps the control connection available while the menu is up."
  ([server client items] (display-menu! server client items nil))
  ([server client items {:keys [title]}]
   (let [args (menu/arguments items title)
         {:keys [pane-id]} (interactive-terminal server client)]
     (when (str/blank? pane-id)
       (throw (ex-info "Client has no active pane" {:type :babashka.tmux/invalid-target :client client})))
     (require-flags! server "display-menu" (cond-> ["-c" "-t"] (some? title) (conj "-T")))
     (future
       (impl/run (dissoc server :control) (into ["display-menu" "-c" client "-t" pane-id] args))
       nil))))

(defn- check-size! [width height]
  (doseq [size [width height] :when (some? size)]
    (when-not (or (pos-int? size) (and (string? size) (re-matches #"(?:[1-9][0-9]?|100)%" size)))
      (throw (ex-info "Expected a positive cell count or a percentage from 1% to 100%"
                      {:type :babashka.tmux/invalid-argument})))))

(defn- popup-options [{:keys [cmd shell width height title cwd env close-on]
                       :or {close-on :manual} :as opts}]
  (when-not (and (map? opts)
                 (or (nil? cmd) (and (vector? cmd) (seq cmd) (every? string? cmd)
                                     (not (str/blank? (first cmd)))))
                 (or (nil? shell) (and (string? shell) (not (str/blank? shell))))
                 (not (and cmd shell))
                 (or (nil? cwd) (string? cwd) (impl/format-expression? cwd))
                 (or (nil? env)
                     (and (map? env)
                          (every? #(and (or (string? %) (keyword? %))
                                        (not (str/blank? (name %)))
                                        (not (str/includes? (name %) "=")))
                                  (keys env)))))
    (throw (ex-info "Expected popup options with optional :cmd or :shell and an :env map"
                    {:type :babashka.tmux/invalid-argument})))
  (check-size! width height)
  (let [flags (case close-on
                :manual []
                :exit ["-E"]
                :success ["-E" "-E"]
                (throw (ex-info "Expected :manual, :exit or :success for :close-on"
                                {:type :babashka.tmux/invalid-argument})))]
    (impl/checked-argv
     (-> flags
         (into (opt "-w" width))
         (into (opt "-h" height))
         (into (opt "-d" (impl/format-arg cwd)))
         (into (opt "-T" (when (some? title) (impl/overlay-text title))))
         (into (impl/env-args env))
         (into (impl/command-args opts))))))

(defn- job-result [server argv]
  ;; tmux forwards the job's status on an unattached command client.
  ;; Preserve diagnostics, timeouts and other transport failures as errors.
  (try
    {:exit 0 :out (impl/run (dissoc server :control) argv)}
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [type exit err out]} (ex-data e)]
        (if (and (= :babashka.tmux/error type) (integer? exit) (= "" err))
          {:exit exit :out out}
          (throw e))))))

(defn display-popup!
  "Run a popup on an attached writable terminal by exact client name.
  Use :cmd (argv), :shell (trusted shell text), or the tmux default.
  Options include :cwd, :env, :title, :width and :height (cells or
  percentages). :close-on is :manual (default), :exit or :success.

  Returns a future yielding {:exit n} from a separate tmux process.
  Closing a running popup or losing its terminal can return 129.
  A zero status can also mean tmux skipped an unavailable overlay."
  ([server client] (display-popup! server client {}))
  ([server client {:keys [width height cwd env title close-on] :as opts}]
   (let [args (popup-options opts)
         {:keys [pane-id]} (interactive-terminal server client)]
     (when (str/blank? pane-id)
       (throw (ex-info "Client has no active pane" {:type :babashka.tmux/invalid-target :client client})))
     (require-flags! server "display-popup"
                     (cond-> ["-c" "-t"]
                       width (conj "-w") height (conj "-h") cwd (conj "-d")
                       (seq env) (conj "-e") title (conj "-T")
                       (#{:exit :success} close-on) (conj "-E")))
     (future
       (select-keys (job-result server (into ["display-popup" "-c" client "-t" pane-id] args))
                    [:exit])))))

(defn clear-overlay!
  "Dismiss the named terminal's current overlay, including a running
  popup or a menu. A replacement overlay can race this request."
  [server client]
  (interactive-terminal server client)
  (require-flags! server "display-popup" ["-C" "-c"])
  (impl/run server ["display-popup" "-C" "-c" client])
  nil)

(defn display-panes!
  "Start the interactive pane picker for an attached terminal named by
  :name from list-clients. Optional :duration-ms is a positive integer.
  Returns nil on acceptance, before the user chooses or cancels.

  With a target-client this is a client overlay. With a target-pane
  tmux enters a shared mode in the terminal's active pane and may zoom
  the window. Client detach and focus changes can race the lookup."
  ([server client] (display-panes! server client nil))
  ([server client {:keys [duration-ms]}]
   (when (and (some? duration-ms)
              (not (and (integer? duration-ms) (<= 1 duration-ms Integer/MAX_VALUE))))
     (throw (ex-info "Expected a positive duration in milliseconds" {:type :babashka.tmux/invalid-argument})))
   (let [{:keys [pane-id]} (interactive-terminal server client)
         usage (:usage (command-info server "display-panes"))
         ;; The meaning of -t changed in tmux 3.8. Never guess from the
         ;; flag alone or fall back to the caller's current pane.
         overlay? (str/includes? (or usage "") "[-t target-client]")
         pane? (str/includes? (or usage "") "[-t target-pane]")]
     (when-not (and (not= overlay? pane?)
                    (or (not overlay?) (usage-flag? usage "-b"))
                    (or (nil? duration-ms) (usage-flag? usage "-d")))
       (throw (ex-info "Unsupported display-panes usage"
                       {:type :babashka.tmux/unsupported :command "display-panes" :usage usage})))
     (when (and pane? (str/blank? pane-id))
       (throw (ex-info "Client has no active pane" {:type :babashka.tmux/invalid-target :client client})))
     (impl/run server (-> ["display-panes" "-t" (if overlay? client pane-id)]
                          (into (flag "-b" overlay?))
                          (into (opt "-d" duration-ms))))
     nil)))

(defn show-messages
  "Return the server-wide message log as lines, newest first. Includes
  commands and diagnostics. tmux does not filter this log by client."
  [server]
  (let [out (impl/run server ["show-messages"])]
    (if (empty? out) [] (str/split-lines out))))

(defn switch-client!
  "Switch `:client` (default current) to a session or pane, or use :next,
  :previous or :last. Options: `:keep-zoom?`, `:no-update-env?`, `:table`."
  ([server target] (switch-client! server target nil))
  ([server target {:keys [client keep-zoom? no-update-env? table]}]
   (impl/run server (-> ["switch-client"]
                        (into (opt "-c" client))
                        (into (flag "-Z" keep-zoom?))
                        (into (flag "-E" no-update-env?))
                        (into (opt "-T" table))
                        (into (case target
                                :next ["-n"] :previous ["-p"] :last ["-l"]
                                (target-args target)))))
   nil))

(defn refresh-client!
  "Redraw `:client` (default current). `:status-only?` redraws the status
  line alone. `:flags` is a tmux client flag string."
  ([server] (refresh-client! server nil))
  ([server {:keys [client status-only? flags]}]
   (impl/run server (-> ["refresh-client"]
                        (into (target-args client))
                        (into (flag "-S" status-only?))
                        (into (opt "-f" flags))))
   nil))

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
                   (impl/checked-argv (mapv impl/escape-arg argv)))))))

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
                       (into (opt "-s" (impl/format-arg name)))
                       (into (opt "-n" (impl/format-arg window-name)))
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
  "True when session `target` exists. Returns false when tmux reports no
  running server or no matching session. Other lookup errors propagate."
  [server target]
  (try
    (impl/run server ["has-session" "-t" target])
    true
    (catch clojure.lang.ExceptionInfo e
      (if (or (impl/no-server? e)
              (str/starts-with? (str (:err (ex-data e))) "can't find session:"))
        false
        (throw e)))))

(defn list-sessions
  "Sessions on the server, or `[]` when no server is running.
  Options: `:fields`, `:extra`, `:filter` (a tmux filter format)."
  ([server] (list-sessions server nil))
  ([server opts]
   (list-command server :session "list-sessions" [] opts)))

(defn session
  "Look up a session by id or name, or return nil if missing. Accepts
  `:fields` and `:extra` as in `list-sessions`."
  ([server target] (session server target nil))
  ([server target opts]
   (lookup server :session (when (some? target) (str target ":")) opts)))

(defn rename-session!
  "Rename a session. The name is literal unless wrapped in `fmt`."
  [server target new-name]
  (impl/run server ["rename-session" "-t" target "--" (impl/format-arg new-name)])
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
                       (into (opt "-n" (impl/format-arg name)))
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

(defn window
  "Look up a window by id, index, name or session:window, or return nil
  if missing. Accepts `:fields` and `:extra` as in `list-windows`."
  ([server target] (window server target nil))
  ([server target opts]
   ;; A bare number would select a pane index in display-message.
   (let [s (str target)]
     (lookup server :window
             (if (or (nil? target) (str/starts-with? s "@") (str/includes? s ":"))
               target (str ":" s))
             opts))))

(defn rename-window!
  "Rename a window. The name is literal unless wrapped in `fmt`."
  [server target new-name]
  (impl/run server ["rename-window" "-t" target "--" (impl/format-arg new-name)])
  nil)

(defn select-window!
  "Make window `target` the current window of its session."
  [server target]
  (impl/run server ["select-window" "-t" target])
  nil)

(defn next-window!
  "Select the next window in session `target`, wrapping at the end."
  [server target]
  (impl/run server ["next-window" "-t" target])
  nil)

(defn previous-window!
  "Select the previous window in session `target`."
  [server target]
  (impl/run server ["previous-window" "-t" target])
  nil)

(defn last-window!
  "Select the most recently visited other window in session `target`."
  [server target]
  (impl/run server ["last-window" "-t" target])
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
  (impl/run server ["select-layout" "-t" target "--" (if (keyword? layout) (name layout) layout)])
  nil)

(defn next-layout!
  "Move window `target` to the next preset layout."
  [server target]
  (impl/run server ["next-layout" "-t" target])
  nil)

(defn previous-layout!
  "Move window `target` to the previous preset layout."
  [server target]
  (impl/run server ["previous-layout" "-t" target])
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

(defn- floating-position [target {:keys [left top]}]
  (when-not (and (string? target) (not (str/blank? target)))
    (throw (ex-info "Expected a pane target" {:type :babashka.tmux/invalid-target})))
  ;; tmux expands formats in geometry arguments. Only accept numbers.
  (doseq [offset [left top] :when (some? offset)]
    (when-not (or (nat-int? offset)
                  (and (string? offset) (re-matches #"(?:[0-9]|[1-9][0-9]|100)%" offset)))
      (throw (ex-info "Expected a nonnegative offset or a percentage from 0% to 100%"
                      {:type :babashka.tmux/invalid-argument}))))
  (into (opt "-X" left) (opt "-Y" top)))

(defn new-pane!
  "Create a floating pane in the window containing target. Returns
  {:session-id :window-id :pane-id}. Requires new-pane (tmux 3.7c, 3.8).
  Options: :cmd or :shell, :cwd, :env, :select? (default false),
  :left, :top, :width and :height in cells or percentages of the window.
  Uses tmux geometry conventions. 3.8 includes borders in explicit sizes
  and positions, 3.7c uses the pane interior."
  ([server target] (new-pane! server target nil))
  ([server target {:keys [width height select? env cwd] :as opts}]
   (check-size! width height)
   (let [geometry (-> (floating-position target opts)
                      (into (opt "-x" width))
                      (into (opt "-y" height)))
         args (-> ["-t" target]
                  (into geometry)
                  (into (flag "-d" (not select?)))
                  (into (start-dir cwd))
                  (into (impl/env-args env))
                  (into (impl/command-args opts)))]
     ;; tmux 3.8 accepts -d but omits it from new-pane's usage.
     (require-flags! server "new-pane"
                     (cond-> (into ["-t" "-P" "-F"] (take-nth 2 geometry))
                       (some? cwd) (conj "-c")
                       (seq env) (conj "-e")))
     (create-command server "new-pane" args))))

(defn move-floating-pane!
  "Reposition a floating pane in its window. Supply :left, :top or both
  in cells or percentages. Requires move-pane -X or -Y (tmux 3.8)."
  [server target opts]
  (let [position (floating-position target opts)]
    ;; Without a coordinate, move-pane moves a source into a split.
    (when (empty? position)
      (throw (ex-info "Expected :left or :top" {:type :babashka.tmux/invalid-argument})))
    (require-flags! server "move-pane" (into ["-t"] (take-nth 2 position)))
    (impl/run server (into ["move-pane" "-t" target] position))
    nil))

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
   (lookup server :pane target opts)))

(defn marked-pane-id
  "The server's marked pane ID, or nil. Linked windows can produce
  several matching rows, all for the same pane."
  [server]
  (:id (first (list-panes server {:all? true :fields [:id] :filter "#{pane_marked}"}))))

(defn- observed-server [server]
  (try (server-info server)
       (catch clojure.lang.ExceptionInfo e
         (when-not (no-server? e) (throw e)))))

(defn- snapshot-rows [server]
  (let [sessions (list-sessions server)]
    (if (empty? sessions)
      {:sessions sessions}
      (try
        {:sessions sessions
         :windows (list-windows server {:all? true})
         :panes (list-panes server {:all? true :extra {:window-index "#{window_index}"}})
         :clients (list-clients server {:extra {:created "#{client_created}"
                                                :session-id "#{session_id}"
                                                :index "#{window_index}"
                                                :window-id "#{window_id}"
                                                :pane-id "#{pane_id}"}})}
        (catch clojure.lang.ExceptionInfo e
          ;; The last session can disappear between lists. Still read server
          ;; identity again to distinguish a restart from a lost target.
          (when-not (= "no current target" (str/trim (str (:err (ex-data e)))))
            (throw e)))))))

(defn- read-snapshot [server before]
  (let [rows (snapshot-rows server)]
    (snapshot/assemble before (observed-server server) rows)))

(defn snapshot
  "Read one server into immutable data, or nil if no server is running.
  :sessions, :windows and :panes are indexed by ID within :server.
  :links is keyed by [session-id index]. :clients and :attachments share
  [client-name pid creation-time] keys.

  Uses at most six commands. The reads are not atomic. A changed server
  or inconsistent references throw :babashka.tmux/inconsistent-snapshot."
  [server]
  (when-let [before (observed-server server)]
    (read-snapshot server before)))

(defn diff-snapshots
  "Compare two snapshot results without contacting tmux. Return a vector
  of events ordered by object kind and ID, with :type, :id, :before and
  :after. An absent or replaced server yields a single boundary event
  without :id. Pass nil only for a confirmed absent server."
  [before after]
  (lifecycle/diff-snapshots before after))

(defn locate
  "Locate the pane identified by TMUX and TMUX_PANE in the process
  environment or an explicit string-keyed map. Reads only that socket.

  Returns :server (server-info), :pane-id, :window-id, :pane-active?,
  :dead?, :launch-session-id and the current :links from a snapshot.
  :session-id is nil when the window belongs to multiple sessions.
  Throws ex-info for missing or invalid variables, a missing or replaced
  server, or a vanished pane."
  ([] (locate (System/getenv)))
  ([env]
   (let [{:keys [socket-path server-pid pane-id launch-session-id]} (impl/parse-location-env env)
         server {:socket-path socket-path}
         info (observed-server server)]
     (when-not info
       (throw (ex-info "No tmux server at the socket recorded in TMUX"
                       {:type :babashka.tmux/no-server :socket-path socket-path})))
     (when-not (= server-pid (:pid info))
       (throw (ex-info "The tmux server PID differs from TMUX"
                       {:type :babashka.tmux/server-changed :expected-pid server-pid :actual-pid (:pid info)})))
     (let [{:keys [panes links]} (read-snapshot server info)
           {:keys [window-id active? dead?]} (get panes pane-id)]
       (when-not window-id
         (throw (ex-info "The pane recorded in TMUX_PANE is gone"
                         {:type :babashka.tmux/pane-not-found :pane-id pane-id})))
       (let [memberships (into {} (filter (fn [[_ link]] (= window-id (:window-id link)))) links)
             sessions (set (map :session-id (vals memberships)))]
         {:server (assoc info :socket-path socket-path) :pane-id pane-id :window-id window-id
          :pane-active? active? :dead? dead? :launch-session-id launch-session-id
          :session-id (when (= 1 (count sessions)) (first sessions))
          :links memberships})))))

(defn select-pane!
  "Make pane `target` active, or select its neighbour in `:direction`
  (:up, :down, :left or :right). `:keep-zoom?` preserves zoom."
  ([server target] (select-pane! server target nil))
  ([server target {:keys [direction keep-zoom?]}]
   (impl/run server (-> ["select-pane" "-t" target]
                        (into (flag "-Z" keep-zoom?))
                        (into (case direction
                                nil [] :up ["-U"] :down ["-D"] :left ["-L"] :right ["-R"]
                                (throw (ex-info "Invalid pane direction" {:type :babashka.tmux/invalid-argument :direction direction}))))))
   nil))

(defn mark-pane!
  "Mark the pane at `target` without selecting it. Replaces the server's
  previous mark. Marking the same pane again leaves the mark in place.
  Throws :babashka.tmux/mark-failed if tmux ignores the request, e.g. under zoom.
  Coordinate concurrent writers because select-pane -m is a toggle."
  [server target]
  (when-not (and (string? target) (not (str/blank? target)))
    (throw (ex-info "Expected a pane target" {:type :babashka.tmux/invalid-target})))
  (require-flags! server "select-pane" ["-m" "-t"])
  (let [{:keys [id mark]} (pane server target {:fields [:id] :extra {:mark "#{pane_marked}"}})]
    (when-not id
      (throw (ex-info "Pane not found" {:type :babashka.tmux/pane-not-found :target target})))
    ;; An unknown format expands to an empty string. Never toggle blindly.
    (when-not (#{"0" "1"} mark)
      (throw (ex-info "tmux cannot report pane marks" {:type :babashka.tmux/unsupported :format "pane_marked"})))
    (when (= "0" mark)
      (impl/run server ["select-pane" "-m" "-t" id])
      (when-not (= "1" (query server id "#{pane_marked}"))
        (throw (ex-info "Pane was not marked" {:type :babashka.tmux/mark-failed :pane-id id})))))
  nil)

(defn clear-pane-mark!
  "Clear the server's mark without changing focus. Safe to repeat."
  [server]
  (require-flags! server "select-pane" ["-M"])
  (impl/run server ["select-pane" "-M"])
  nil)

(defn last-pane!
  "Select the most recently active other pane in window `target`."
  [server target]
  (impl/run server ["last-pane" "-t" target])
  nil)

(defn set-pane-title!
  "Set the title of pane `target`. The title is literal unless wrapped in `fmt`."
  [server target title]
  (impl/run server ["select-pane" "-T" (impl/format-arg title) "-t" target])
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
                          (into (when command ["--" command]))))
     nil)))

(defn clear-history!
  "Remove the scrollback of pane `target`."
  [server target]
  (impl/run server ["clear-history" "-t" target])
  nil)

(defn pane-identity
  "What identifies the process in pane `target`:
  `{:pane-id :pane-pid :server-pid :server-start-time}`. tmux reuses pane
  ids after a server restart and keeps them when a pane is respawned.
  `:pane-pid` is nil when the pane has no running process."
  [server target]
  (let [fs [[:pane-id "#{pane_id}" :str]
            ;; 3.5a and 3.7c still report the old pid after the process exits.
            [:pane-pid "#{?pane_dead,,#{pane_pid}}" :int]
            [:server-pid "#{pid}" :int]
            [:server-start-time "#{start_time}" :int]]]
    (query-record server target fs)))

(defn same-pane?
  "True when `identity` (from `pane-identity`) still names a pane on
  `server` with the same process. False once that process exits or is
  replaced, the pane is gone, or the server has restarted."
  [server identity]
  (try
    (= identity (pane-identity server (:pane-id identity)))
    (catch clojure.lang.ExceptionInfo _ false)))

;;;; Input and output

(defn bind-key!
  "Bind a key to a tmux command string or argument vector. Options:
  `:table` (default prefix, use root for no prefix), `:repeat?`, `:note`."
  ([server key command] (bind-key! server key command nil))
  ([server key command {:keys [table repeat? note]}]
   (when-not (or (string? command) (and (vector? command) (seq command)))
     (throw (ex-info "Expected a tmux command string or nonempty vector"
                     {:type :babashka.tmux/invalid-argument :key key})))
   (impl/run server (-> ["bind-key"]
                        (into (opt "-T" table))
                        (into (flag "-r" repeat?))
                        (into (opt "-N" note))
                        (conj "--" key)
                        (into (if (string? command) [command] command))))
   nil))

(defn unbind-key!
  "Remove a binding from `:table` (default prefix). `:quiet?` ignores missing keys."
  ([server key] (unbind-key! server key nil))
  ([server key {:keys [table quiet?]}]
   (impl/run server (-> ["unbind-key"] (into (opt "-T" table))
                        (into (flag "-q" quiet?)) (conj "--" key)))
   nil))

(defn list-keys
  "Return tmux's bind-key command lines as a vector of strings, preserving
  tmux quoting. `:notes?` requests human-readable key descriptions instead."
  ([server] (list-keys server nil))
  ([server {:keys [notes?]}]
   (try
     (let [out (impl/run server (into ["list-keys"] (flag "-N" notes?)))]
       (if (empty? out) [] (str/split-lines out)))
     (catch clojure.lang.ExceptionInfo e
       (if (impl/no-server? e) [] (throw e))))))

(defn send-prefix!
  "Send the session's prefix key to a pane. Use `:secondary?` for prefix2."
  ([server target] (send-prefix! server target nil))
  ([server target {:keys [secondary?]}]
   (impl/run server (into ["send-prefix" "-t" target] (flag "-2" secondary?)))
   nil))

(defn copy-mode!
  "Enter copy mode on a pane. `:page` may be :up or :down to scroll one
  page on entry. `:exit-at-bottom?` exits when scrolling back to the bottom.
  Send copy-mode commands with `send-keys!` and `:copy-mode? true`."
  ([server target] (copy-mode! server target nil))
  ([server target {:keys [page exit-at-bottom?]}]
   (impl/run server (-> ["copy-mode" "-t" target]
                        (into (flag "-e" exit-at-bottom?))
                        (into (case page
                                nil [] :up ["-u"] :down ["-d"]
                                (throw (ex-info "Invalid page direction" {:type :babashka.tmux/invalid-argument :page page}))))))
   nil))

(defn send-client-keys!
  "Send a key name or sequence of keys through the key tables of the
  attached client named by :name from list-clients. Unbound keys can reach
  the active pane. Returns nil when tmux accepts the request. The client
  can detach between validation and delivery."
  [server client keys]
  (let [keys (if (string? keys) [keys] keys)]
    (when-not (and (sequential? keys) (seq keys) (every? #(and (string? %) (seq %)) keys))
      (throw (ex-info "Expected one or more nonempty keys" {:type :babashka.tmux/invalid-argument})))
    (let [argv (impl/checked-argv (into ["send-keys" "-K" "-c" client "--"] keys))
          destination (attached-client server client)]
      (when (:readonly? destination)
        (throw (ex-info "Client is read-only" {:type :babashka.tmux/read-only-client :client client})))
      (check-sender! server)
      (require-flags! server "send-keys" ["-K" "-c"])
      ;; On 3.8 a binding sent over another control client can expand
      ;; client_name against the sender. Use a separate, unattached client.
      (impl/run (dissoc server :control) argv)
      nil)))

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
  ([server target keys {:keys [literal? hex? repeat copy-mode? reset?] :as opts}]
   (when (contains? opts :client)
     (throw (ex-info "Use send-client-keys! to target a client" {:type :babashka.tmux/invalid-target})))
   (impl/run server (-> ["send-keys"]
                        (into (flag "-l" literal?))
                        (into (flag "-H" hex?))
                        (into (flag "-X" copy-mode?))
                        (into (flag "-R" reset?))
                        (into (opt "-N" repeat))
                        (into (target-args target))
                        (conj "--")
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
  - `:mode?` capture the current mode screen (requires capture-pane -M)
  - `:quiet?` suppress errors for an absent alternate screen
  - `:octal?` escape non-printable characters as octal
  - `:trailing-spaces?` keep trailing spaces"
  ([server target] (capture-pane server target nil))
  ([server target {:keys [start end escapes? join? alternate? mode? quiet? octal? trailing-spaces?]}]
   (impl/run server (-> ["capture-pane" "-p"]
                        (into (flag "-e" escapes?))
                        (into (flag "-J" join?))
                        (into (flag "-a" alternate?))
                        (into (flag "-M" mode?))
                        (into (flag "-q" quiet?))
                        (into (flag "-C" octal?))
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
   (impl/run server (-> ["set-buffer"] (into (flag "-a" append?)) (into (opt "-b" name)) (conj "--" data)))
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
   (impl/run server (-> ["save-buffer"]
                        (into (flag "-a" append?))
                        (into (opt "-b" name))
                        (conj "--" (impl/format-arg path))))
   nil))

(defn list-buffers
  "Paste buffers. Options: `:fields`, `:extra`, `:filter`."
  ([server] (list-buffers server nil))
  ([server opts]
   (list-command server :buffer "list-buffers" [] opts)))

(defn rename-buffer!
  "Rename an existing paste buffer in place. Both names are literal,
  nonempty strings. The new name must omit backslashes and control
  characters for portability. An unchanged name is a no-op.

  Throws :babashka.tmux/buffer-not-found for a missing source and
  :babashka.tmux/buffer-exists
  for an occupied destination unless :replace? is true. The name check
  and rename are separate calls. Coordinate concurrent writers."
  ([server old-name new-name] (rename-buffer! server old-name new-name nil))
  ([server old-name new-name {:keys [replace?]}]
   (when-not (every? #(and (string? %) (seq %)) [old-name new-name])
     (throw (ex-info "Expected two nonempty buffer names" {:type :babashka.tmux/invalid-argument})))
   (impl/checked-argv [old-name new-name])
   ;; Newer tmux releases escape backslashes, changing the collision target.
   (when (re-find #"[\\\p{Cc}]" new-name)
     (throw (ex-info "New buffer name contains a backslash or control character"
                     {:type :babashka.tmux/invalid-argument})))
   (require-flags! server "set-buffer" ["-b" "-n"])
   (let [names (into #{} (map :name) (list-buffers server {:fields [:name]}))]
     (when-not (contains? names old-name)
       (throw (ex-info "Unknown buffer" {:type :babashka.tmux/buffer-not-found :name old-name})))
     (when-not (= old-name new-name)
       (when (and (contains? names new-name) (not (true? replace?)))
         (throw (ex-info "Buffer already exists" {:type :babashka.tmux/buffer-exists :name new-name})))
       (impl/run server ["set-buffer" "-b" old-name "-n" new-name])))
   nil))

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
                    {:type :babashka.tmux/invalid-argument
                     :scope scope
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
                        (conj "--" (name option) (str value))))
   nil))

(defn unset-option!
  "Unset `option`, so it inherits again. Options: `:scope`, `:target`."
  ([server option] (unset-option! server option nil))
  ([server option {:keys [scope target]}]
   (impl/run server (-> ["set-option" "-u"]
                        (into (scope-args scope))
                        (into (target-args target))
                        (conj "--" (name option))))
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
                                  (conj "--" (name option))))]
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
                        (conj "--" (name var) (str value))))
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
                        (conj "--" (name var))))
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
                    {:type :babashka.tmux/invalid-argument
                     :scope scope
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
                        (conj "--" (name hook) command)))
   nil))

(defn unset-hook!
  "Unset `hook`. Options: `:scope`, `:target`."
  ([server hook] (unset-hook! server hook nil))
  ([server hook {:keys [scope target]}]
   (impl/run server (-> ["set-hook" "-u"]
                        (into (hook-scope-args scope))
                        (into (target-args target))
                        (conj "--" (name hook))))
   nil))

(defn run-hook!
  "Run the commands of `hook` now. Options: `:scope`, `:target`."
  ([server hook] (run-hook! server hook nil))
  ([server hook {:keys [scope target]}]
   (impl/run server (-> ["set-hook" "-R"]
                        (into (hook-scope-args scope))
                        (into (target-args target))
                        (conj "--" (name hook))))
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

;;;; Configuration files

(defn- source-args [{:keys [target parse-only? verbose? quiet? format?]}]
  (-> ["source-file"]
      (into (target-args target))
      (into (flag "-n" parse-only?))
      (into (flag "-v" verbose?))
      (into (flag "-q" quiet?))
      (into (flag "-F" format?))
      (conj "--")))

(defn source-file!
  "Load a tmux config path or vector of paths. tmux expands globs.
  Options: `:target`, `:parse-only?`, `:verbose?`, `:quiet?` (missing files),
  `:format?` (expand path formats). Returns stdout."
  ([server path] (source-file! server path nil))
  ([server path opts]
   (let [paths (if (sequential? path) path [path])]
     (when (or (empty? paths) (some #(or (str/blank? (str %)) (= "-" (str %))) paths))
       (throw (ex-info "Expected file paths; use source-string! for stdin"
                     {:type :babashka.tmux/invalid-argument})))
     (impl/run server (into (source-args opts) paths)))))

(defn source-string!
  "Read trusted tmux configuration over stdin. Options: `:target`,
  `:parse-only?`, `:verbose?`. Returns stdout."
  ([server config] (source-string! server config nil))
  ([server config opts]
   (when-not (string? config)
     (throw (ex-info "Expected a tmux configuration string" {:type :babashka.tmux/invalid-argument})))
   (impl/run server (conj (source-args opts) "-") {:in config})))

;;;; Server jobs and conditionals

(defn- shell-job-command [{:keys [cmd shell cwd include-stderr?] :as opts}]
  (when-not (and (map? opts)
                 (every? #{:cmd :shell :cwd :include-stderr? :timeout-ms} (keys opts))
                 (or (and (nil? shell) (vector? cmd) (seq cmd) (every? string? cmd)
                          (not (str/blank? (first cmd))) (not (str/starts-with? (first cmd) "-")))
                     (and (nil? cmd) (string? shell) (not (str/blank? shell))))
                 (or (nil? cwd) (and (string? cwd) (str/starts-with? cwd "/")))
                 (or (nil? include-stderr?) (boolean? include-stderr?)))
    (throw (ex-info "Expected :cmd or :shell, optional absolute :cwd, :include-stderr? and :timeout-ms"
                    {:type :babashka.tmux/invalid-argument})))
  (when (contains? opts :timeout-ms) (impl/check-timeout! (:timeout-ms opts)))
  ;; Native -c silently falls back to home on failure. Extra run-shell
  ;; arguments are format parameters on newer versions, never process argv.
  (let [script (str (when cwd (str "cd " (impl/shell-quote cwd) " || exit 1\n"))
                    (if cmd (str "exec " (str/join " " (map impl/shell-quote cmd))) shell))]
    ;; A doubled hash before '[' survives format expansion as two hashes.
    (str/replace script "#" "#{a:35}")))

(defn run-shell!
  "Run a foreground job on the tmux server using a separate client.
  Supply :cmd (a nonempty vector of strings for an external program)
  or :shell (trusted shell text). Both keep tmux formats literal.
  Options: absolute :cwd, :include-stderr? (requires -E), :timeout-ms.
  Returns {:exit n :out text}. tmux adds line endings and includes the
  command in its diagnostic for nonzero exits. A timeout stops the client,
  but the server job may continue."
  [server {:keys [include-stderr?] :as opts}]
  (let [script (shell-job-command opts)
        argv (impl/checked-argv (-> ["run-shell"]
                                    (into (flag "-E" include-stderr?))
                                    (conj "--" script)))]
    (if include-stderr?
      (require-flags! server "run-shell" ["-E"])
      (when-not (supports-command? server "run-shell")
        (throw (ex-info "tmux does not advertise run-shell" {:type :babashka.tmux/unsupported :command "run-shell"}))))
    (check-sender! server)
    (job-result (merge server (select-keys opts [:timeout-ms])) argv)))

(defn- conditional! [server pane-id predicate then otherwise]
  (when-not (and (string? pane-id) (re-matches #"%(?:0|[1-9]\d*)" pane-id))
    (throw (ex-info "Expected a pane ID" {:type :babashka.tmux/invalid-target})))
  ;; source-file -t gives the condition and branches the same context.
  ;; A stale target can silently fall back to the active pane.
  (let [guard (str "#{==:#{pane_id}," pane-id "}")
        marker (str (random-uuid))
        missing (str "display-message -p " marker)
        format? (impl/format-expression? predicate)
        branch (fn [argv]
                 (let [cmd (impl/nested-command argv)]
                   ;; A shell job yields the command queue. Check the pane
                   ;; again before the selected command can use its context.
                   (impl/quote-arg
                    (if format? cmd (impl/command-line ["if-shell" "-F" guard cmd missing])))))
        test (if format?
               (impl/command-line ["if-shell" "-F" "--" (:expression predicate)])
               ;; Keep the config on one line, including a checked cd and
               ;; any newlines inside shell arguments.
               (str "if-shell -- "
                    (str/escape (impl/quote-arg predicate)
                                {\newline "'\"\\n\"'" \return "'\"\\r\"'"})))
        script (str (impl/command-line ["if-shell" "-F" guard])
                    " { " test " " (branch then)
                    (when (some? otherwise) (str " " (branch otherwise)))
                    " } { " missing " }\n")]
    (require-flags! server "if-shell" ["-F"])
    (require-flags! server "source-file" ["-t"])
    (check-sender! server)
    (let [out (source-string! server script {:target pane-id})]
      (when (= out (str marker "\n"))
        (throw (ex-info "Pane not found" {:type :babashka.tmux/pane-not-found :target pane-id})))
      out)))

(defn if-format!
  "Test a trusted fmt at an exact pane ID and return the chosen command's
  stdout. Empty results and those starting with 0 are false. Each branch
  is one trusted tmux command vector of single-line strings. An omitted
  false branch does nothing. Commands default to the target pane.
  Uses a separate tmux client, even with a control connection."
  ([server pane-id condition then] (if-format! server pane-id condition then nil))
  ([server pane-id condition then otherwise]
   (when-not (and (impl/format-expression? condition)
                  (impl/control-safe? [(:expression condition)]))
     (throw (ex-info "Expected a single-line tmux fmt condition" {:type :babashka.tmux/invalid-argument})))
   (conditional! server pane-id condition then otherwise)))

(defn if-shell!
  "Run a foreground shell test for an exact pane ID. Supply :cmd (argv)
  or :shell (trusted shell text), optional absolute :cwd and :timeout-ms.
  Exit zero selects then. Other exits select otherwise, if supplied.
  Each branch is one trusted tmux command vector of single-line strings.
  Returns the chosen command's stdout or an empty string for no branch.
  The test's own output is discarded. A timeout may leave the job running."
  ([server pane-id opts then] (if-shell! server pane-id opts then nil))
  ([server pane-id opts then otherwise]
   (when (and (map? opts) (contains? opts :include-stderr?))
     (throw (ex-info "Shell conditions discard output" {:type :babashka.tmux/invalid-argument})))
   (let [predicate (shell-job-command opts)]
     (impl/checked-argv [predicate])
     (conditional! (cond-> server (:timeout-ms opts) (assoc :timeout-ms (:timeout-ms opts)))
                   pane-id predicate then otherwise))))

;;;; Channels

(defn wait-for!
  "tmux channels. With no options, block until `channel` is signalled.
  `:signal?` wakes the waiters; `:lock?` blocks until the channel's lock is
  free and takes it; `:unlock?` releases it.
  A dedicated client handles the wait, so the same control connection
  remains usable. `:timeout-ms` limits the wait."
  ([server channel] (wait-for! server channel nil))
  ([server channel {:keys [signal? lock? unlock?] :as opts}]
   (when (> (count (filter identity [signal? lock? unlock?])) 1)
     (throw (ex-info "Choose only one channel operation" {:type :babashka.tmux/invalid-argument :channel channel})))
   (impl/run server (-> ["wait-for"]
                        (into (flag "-S" signal?))
                        (into (flag "-L" lock?))
                        (into (flag "-U" unlock?))
                        (conj "--" channel))
             (select-keys opts [:timeout-ms]))
   nil))
