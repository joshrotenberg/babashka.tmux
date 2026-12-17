(ns clj-tmux.impl
  "Internals: argv building, escaping, running tmux, parsing format output and
  classifying errors. Not part of the public API."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(set! *warn-on-reflection* true)

;;;; Escaping

(defn checked-argv
  "Reject NUL before starting a process or sending any part of a command list."
  [argv]
  (when (some #(and (string? %) (str/includes? % "\u0000")) argv)
    (throw (ex-info "tmux arguments cannot contain NUL" {:type :clj-tmux.core/invalid-argument})))
  argv)

(defn escape-arg
  "Escape an argument so tmux does not read a trailing `;` as a command
  separator. tmux drops a bare trailing `;` and removes exactly one
  backslash from a trailing `\\;`, so one backslash is inserted before the
  final `;`. Other arguments are returned unchanged."
  [s]
  (let [s (str s)]
    (if (str/ends-with? s ";")
      (str (subs s 0 (dec (count s))) "\\;")
      s)))

(defrecord Format [expression])

(defn format-expression? [value]
  (instance? Format value))

(defn format-arg
  "Encode a value for an argument tmux always expands. Preserve nil for
  optional arguments. Never apply this to plain argv positions."
  [value]
  (cond
    (nil? value) nil
    (format-expression? value) (:expression value)
    :else (str/replace (str value) "#" "##")))

(defn overlay-text [value]
  (let [format? (format-expression? value)
        s (if format? (:expression value) value)]
    (when-not (and (string? s) (not (str/blank? s)) (not (re-find #"\p{Cc}" s)))
      (throw (ex-info "Expected a nonempty single-line overlay string or format"
                      {:type :clj-tmux.core/invalid-argument})))
    ;; tmux expands formats, then interprets style sequences. Emit
    ;; two hashes per literal hash for the second pass. Simply doubling
    ;; hashes changes meaning before '[' and in runs of adjacent hashes.
    (if format? s (str/replace s "#" "#{?pane_id,####,}"))))

(defn shell-quote
  "Quote a string for POSIX sh."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn command-args
  "Positional arguments for a pane command, from `:cmd` (an argv vector) or
  `:shell` (a string run by `sh -c`). End tmux option parsing before the
  program name, which may itself start with a dash.

  tmux runs a single command argument through `sh -c`, so a one-item `:cmd` is
  shell-quoted to keep it literal. With two or more items tmux runs the argv
  directly."
  [{:keys [cmd shell]}]
  (when (and cmd shell)
    (throw (ex-info "Pass :cmd or :shell, not both" {:type :clj-tmux.core/invalid-argument :cmd cmd :shell shell})))
  (cond
    shell ["--" (str shell)]
    (nil? cmd) []
    (string? cmd) (throw (ex-info ":cmd must be a vector of strings; use :shell for a shell string"
                                  {:type :clj-tmux.core/invalid-argument :cmd cmd}))
    (empty? cmd) []
    (= 1 (count cmd)) ["--" (shell-quote (first cmd))]
    :else (into ["--"] (map str) cmd)))

(defn env-args
  "`-e NAME=VALUE` pairs for a map of environment variables."
  [env]
  (into [] (mapcat (fn [[k v]] ["-e" (str (name k) "=" v)])) env))

;;;; Option maps to flags

(defn flag
  "`[f]` when `v` is truthy."
  [f v]
  (if v [f] []))

(defn opt
  "`[f (str v)]` when `v` is not nil."
  [f v]
  (if (some? v) [f (str v)] []))

(defn target-args [target]
  (opt "-t" target))

;;;; Server map

(defn- env-value [env variable]
  (if-some [value (get env variable)]
    value
    (throw (ex-info (str "Missing " variable)
                    {:type :clj-tmux.core/missing-env :variable variable}))))

(defn- invalid-env! [variable]
  (throw (ex-info (str "Invalid " variable)
                  {:type :clj-tmux.core/invalid-env :variable variable})))

(defn parse-location-env
  "Parse only tmux's two environment entries. The socket path can contain
  commas, so match the numeric suffix from the right."
  [env]
  (let [tmux (env-value env "TMUX")
        [_ path pid session] (when (string? tmux)
                               (re-matches #"([^\u0000]+),([1-9]\d*),(-1|0|[1-9]\d*)" tmux))
        pid (some-> pid parse-long)
        session (some-> session parse-long)]
    ;; tmux writes a signed session number (-1 if absent) and an unsigned pane ID.
    (when-not (and (not (str/blank? path))
                   pid (<= pid Integer/MAX_VALUE)
                   session (<= session Integer/MAX_VALUE))
      (invalid-env! "TMUX"))
    (let [pane (env-value env "TMUX_PANE")
          n (when (string? pane) (some-> (re-matches #"%(0|[1-9]\d*)" pane) second parse-long))]
      (when-not (and n (<= n 0xffffffff))
        (invalid-env! "TMUX_PANE"))
      {:socket-path path :server-pid pid :pane-id pane
       :launch-session-id (when-not (= -1 session) (str "$" session))})))

(def ^:private socket-path-limit
  "Bytes available for a unix socket path, without the trailing NUL."
  (let [os (str/lower-case (System/getProperty "os.name"))]
    (if (str/includes? os "mac") 103 107)))

(def ^:private uid
  (delay
    (try
      (-> (p/shell {:out :string :err :string} "id" "-u") :out str/trim)
      (catch Exception _ nil))))

(defn socket-name-path
  "The socket path tmux uses for `-L name`. On macOS `/tmp` resolves to
  `/private/tmp`."
  [socket-name]
  (when-let [u @uid]
    (let [dir (or (System/getenv "TMUX_TMPDIR") "/tmp")
          dir (str (fs/canonicalize dir))]
      (str dir "/tmux-" u "/" socket-name))))

(defn check-socket-path!
  [{:keys [socket-name socket-path]}]
  (let [path (or socket-path (when socket-name (socket-name-path socket-name)))]
    (when (and path (> (count (.getBytes ^String path "UTF-8")) socket-path-limit))
      (throw (ex-info (str "tmux socket path is longer than " socket-path-limit " bytes: " path)
                      {:type :clj-tmux.core/socket-path-too-long
                       :socket-path path})))))

(defn server-args
  "Global tmux arguments for a server map."
  [{:keys [socket-name socket-path] :as server}]
  (when (and socket-name socket-path)
    (throw (ex-info "Pass :socket-name or :socket-path, not both" {:type :clj-tmux.core/invalid-argument :server server})))
  (let [config (if (contains? server :config)
                 (:config server)
                 (when (or socket-name socket-path) "/dev/null"))]
    (-> []
        (into (opt "-L" socket-name))
        (into (opt "-S" socket-path))
        (into (opt "-f" config)))))

(defn base-argv
  "The tmux binary and global arguments. `-u` keeps tmux from replacing
  non-ASCII characters and tabs in its output with `_` when the
  environment does not name a UTF-8 locale."
  [server]
  (into [(or (:tmux server) "tmux") "-u"] (server-args server)))

;;;; Errors

(defn no-server-error?
  "True when tmux stderr says no server is running. Only anchored forms count:
  socket paths can contain these phrases, and `Permission denied` may mean the
  server is alive."
  [err]
  (boolean
   (some (fn [line]
           (or (str/starts-with? line "no server running on ")
               (and (str/starts-with? line "error connecting to ")
                    (or (str/ends-with? line " (No such file or directory)")
                        (str/ends-with? line " (Connection refused)")))))
         (str/split-lines (str err)))))

(defn error-type [err]
  (if (no-server-error? err)
    :clj-tmux.core/no-server
    :clj-tmux.core/error))

(defn no-server? [ex]
  (= :clj-tmux.core/no-server (:type (ex-data ex))))

;;;; Running

(def sep
  "A command separator in an argument vector. A `\";\"` string is data."
  ::sep)

(defn separators
  "Replace `\";\"` strings in `args` with `sep`, for the raw interfaces where
  `\";\"` separates commands."
  [args]
  (mapv #(if (= ";" %) sep %) args))

(defn control-safe?
  "True when `args` can be sent on one control mode command line."
  [args]
  (not-any? #(and (string? %) (re-find #"[\n\r\u0000]" %)) args))

(defn quote-arg
  "Quote `s` for a tmux command line. Single quotes keep `$`, `~`, `#`,
  `{`, `;` and `\\` literal; an embedded `'` is written as `'\"'\"'`."
  [s]
  (str "'" (str/replace (str s) "'" "'\"'\"'") "'"))

(defn command-line
  "One command (a vector of arguments, the first the command name) as a
  tmux command line."
  [[cmd & args]]
  (when-not (control-safe? (cons (str cmd) (map str args)))
    (throw (ex-info "Control mode arguments cannot contain LF, CR or NUL"
                    {:type :clj-tmux.core/invalid-argument :args (vec (cons cmd args))})))
  (str/join " " (cons (if (re-matches #"[a-z][a-z-]*" (str cmd)) cmd (quote-arg cmd))
                      (map quote-arg args))))

(defn nested-command [command]
  (when-not (and (vector? command) (seq command) (every? string? command)
                 (not (str/blank? (first command))) (control-safe? command))
    (throw (ex-info "Expected one tmux command as a vector of single-line strings"
                    {:type :clj-tmux.core/invalid-argument})))
  (command-line command))

(defn check-timeout! [timeout-ms]
  (when-not (pos-int? timeout-ms)
    (throw (ex-info ":timeout-ms must be a positive integer" {:type :clj-tmux.core/invalid-argument :timeout-ms timeout-ms}))))

(defn- run-process
  [server args {:keys [in escape? timeout-ms] :or {escape? true}}]
  (check-socket-path! server)
  (let [args (mapv (fn [a] (cond (= sep a) ";"
                                  escape? (escape-arg a)
                                  :else a))
                   args)
        argv (checked-argv (into (base-argv server) args))
        opts (cond-> {:out :string :err :string :continue true}
               (some? in) (assoc :in in)
               (:env server) (assoc :env (:env server))
               (:extra-env server) (assoc :extra-env (:extra-env server)))
        proc (apply p/process opts argv)
        result (try
                 (if timeout-ms (deref proc timeout-ms ::timeout) @proc)
                 (catch InterruptedException e
                   (.destroyForcibly ^Process (:proc proc))
                   (throw e)))
        {:keys [exit out err]} result]
    (when (= ::timeout result)
      ;; Only stop this client. The server may have already run the command.
      (.destroyForcibly ^Process (:proc proc))
      (throw (ex-info (str "Timed out after " timeout-ms " ms waiting for " (first args))
                      {:type :clj-tmux.core/timeout :cmd argv :timeout-ms timeout-ms})))
    (if (zero? exit)
      out
      (throw (ex-info (str "tmux: " (str/trim (str err)))
                      {:type (error-type err)
                       :cmd argv
                       :exit exit
                       :out out
                       :err err})))))

(def ^:private subprocess-only
  ;; kill-server ends the control client before it can answer. show-buffer
  ;; output must be exact, and control mode adds a final newline.
  ;; A waiting client cannot process another command to signal itself.
  #{"kill-server" "show-buffer" "showb" "wait-for" "wait"})

(defn- needs-subprocess? [args]
  (loop [args (seq args)]
    (when args
      (or (subprocess-only (first args))
          (recur (next (drop-while #(not= sep %) args)))))))

(defn run
  "Run tmux with `args` against `server` and return stdout. Throws
  `ex-info` on failure with `:type`, `:cmd`, `:exit`, `:out` and `:err`.

  With `:control` in the server map (a connection from
  `clj-tmux.control/connect`), the command goes over that connection,
  unless it needs stdin, uses `:escape? false`, has an argument containing
  LF or CR, or includes `kill-server`, `wait-for` or `show-buffer`. These
  run as a subprocess. NUL is invalid in arguments on either transport.

  `sep` in `args` separates commands. For a subprocess every other argument
  is escaped with `escape-arg` unless `:escape? false`, so a `\";\"` string is
  passed as data."
  ([server args] (run server args nil))
  ([server args {:keys [in escape?] :or {escape? true} :as opts}]
   (let [args (mapv #(if (= sep %) % (str %)) args)
         control (:control server)
         timeout-ms (get opts :timeout-ms (:timeout-ms server))]
     (when (some? timeout-ms) (check-timeout! timeout-ms))
     (if (and control (nil? in) escape? (control-safe? args)
              (not (needs-subprocess? args)))
       ((:run control) args timeout-ms)
       (run-process server args (assoc opts :timeout-ms timeout-ms))))))

;;;; Formats

(defn coerce [kind ^String s]
  (case kind
    :int (when-not (str/blank? s) (parse-long (str/trim s)))
    :bool (= "1" s)
    :str (when-not (= "" s) s)
    s))

(defn record-format
  "Build a tmux format and its parsing metadata together. Field values can
  contain newlines or any fixed separator. Use fresh printable markers for
  each request, including an explicit end marker for the last field."
  [fields]
  (let [token (random-uuid)
        separator (str "<" token ":field>")
        end (str "<" token ":end>")]
    {:fields fields
     :separator separator
     :end end
     :format (str (str/join separator (map second fields)) end)}))

(defn- malformed! [reason data]
  ;; Do not include raw output. It may contain paths or user option values.
  (throw (ex-info "Malformed tmux format output"
                  (assoc data :type :clj-tmux.core/malformed-output :reason reason))))

(defn parse-records
  "Parse complete records from stdout, retaining newlines inside fields."
  [{:keys [fields separator end]} out]
  (let [boundary (re-pattern (java.util.regex.Pattern/quote (str end "\n")))
        delimiter (re-pattern (java.util.regex.Pattern/quote separator))
        rows (str/split out boundary -1)]
    (when-not (empty? (peek rows))
      (malformed! :incomplete-record {}))
    (mapv (fn [row]
            (let [values (if (and (empty? fields) (empty? row)) []
                           (str/split row delimiter -1))]
              (when-not (= (count fields) (count values))
                (malformed! :field-count {:expected (count fields) :actual (count values)}))
              (into {} (map (fn [[k _ kind] v] [k (coerce kind v)]) fields values))))
          (pop rows))))

(defn parse-record [spec out]
  (let [rows (parse-records spec out)]
    (when-not (= 1 (count rows))
      (malformed! :record-count {:expected 1 :actual (count rows)}))
    (first rows)))

(defn select-fields
  "Field triples from `spec` (an ordered seq of triples) for the keys in
  `only` (all when nil), plus `extra`, a map of key to format string."
  [spec only extra]
  (let [only (when only (set only))
        unknown (when only (remove (set (map first spec)) only))]
    (when (seq unknown)
      (throw (ex-info (str "Unknown fields: " (str/join ", " unknown))
                      {:type :clj-tmux.core/invalid-argument
                       :unknown (vec unknown) :known (mapv first spec)})))
    (-> (if only (filterv (comp only first) spec) (vec spec))
        (into (map (fn [[k f]] [k f :str])) extra))))

;;;; show-options and show-environment output

(defn unquote-value
  "Undo tmux's quoting of option values in `show-options` output."
  [^String v]
  (cond
    (and (>= (count v) 2) (str/starts-with? v "\"") (str/ends-with? v "\""))
    ;; tmux escapes \t, \n, \r, control bytes as \ooo, and \ " $ with a
    ;; backslash.
    (str/replace (subs v 1 (dec (count v)))
                 #"\\([0-7]{3}|.)"
                 (fn [[_ e]]
                   (case e
                     "t" "\t"
                     "n" "\n"
                     "r" "\r"
                     (if (= 3 (count e))
                       (str (char (Integer/parseInt e 8)))
                       e))))

    (and (>= (count v) 2) (str/starts-with? v "'") (str/ends-with? v "'"))
    (subs v 1 (dec (count v)))

    :else v))

(defn parse-options
  "`name value` lines to a map of name to value. An option shown without a
  value maps to nil."
  [out]
  (into (sorted-map)
        (comp (remove str/blank?)
              (map (fn [line]
                     (let [i (str/index-of line " ")]
                       (if i
                         [(subs line 0 i) (unquote-value (subs line (inc i)))]
                         [line nil])))))
        (str/split-lines (str out))))

(defn parse-environment
  "`NAME=value` lines to a map. `-NAME` (marked for removal) maps to nil."
  [out]
  (into (sorted-map)
        (comp (remove str/blank?)
              (map (fn [line]
                     ;; A name may itself start with a dash. Only a line
                     ;; without an assignment denotes removal.
                     (if-let [i (str/index-of line "=")]
                       [(subs line 0 i) (subs line (inc i))]
                       (if (str/starts-with? line "-")
                         [(subs line 1) nil]
                         (malformed! :environment-entry {}))))))
        (str/split-lines (str out))))

(defn complete-utf8-length
  "The length of the longest prefix of `bs` (up to `n` bytes) that does not
  end inside a UTF-8 sequence."
  [^bytes bs n]
  (loop [i (dec n) back 0]
    (if (or (< i 0) (> back 3))
      n
      (let [b (bit-and (aget bs i) 0xff)]
        (cond
          (< b 0x80) n
          (= 0x80 (bit-and b 0xc0)) (recur (dec i) (inc back))
          :else (let [len (cond (= 0xc0 (bit-and b 0xe0)) 2
                                (= 0xe0 (bit-and b 0xf0)) 3
                                (= 0xf0 (bit-and b 0xf8)) 4
                                :else 1)]
                  (if (>= (- n i) len) n i)))))))

;;;; Socket files

(defn file-key
  "The (device, inode) key of a file, or nil."
  [path]
  (try
    (.fileKey ^java.nio.file.attribute.BasicFileAttributes
     (java.nio.file.Files/readAttributes
      (fs/path path)
      java.nio.file.attribute.BasicFileAttributes
      ^"[Ljava.nio.file.LinkOption;" (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS])))
    (catch Exception _ nil)))
