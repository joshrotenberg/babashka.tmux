(ns babashka.tmux.impl
  "Internals: argv building, escaping, running tmux, parsing format output and
  classifying errors. Not part of the public API."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(set! *warn-on-reflection* true)

;;;; Escaping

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

(defn escape-start-dir
  "tmux expands formats in start directories, so `#` is doubled."
  [dir]
  (str/replace (str dir) "#" "##"))

(defn shell-quote
  "Quote a string for POSIX sh."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn command-args
  "Positional arguments for a pane command, from `:cmd` (an argv vector) or
  `:shell` (a string run by `sh -c`).

  tmux runs a single command argument through `sh -c`, so a one-item `:cmd` is
  shell-quoted to keep it literal. With two or more items tmux runs the argv
  directly."
  [{:keys [cmd shell]}]
  (when (and cmd shell)
    (throw (ex-info "Pass :cmd or :shell, not both" {:cmd cmd :shell shell})))
  (cond
    shell [(str shell)]
    (nil? cmd) []
    (string? cmd) (throw (ex-info ":cmd must be a vector of strings; use :shell for a shell string"
                                  {:cmd cmd}))
    (empty? cmd) []
    (= 1 (count cmd)) [(shell-quote (first cmd))]
    :else (mapv str cmd)))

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
                      {:type :babashka.tmux/socket-path-too-long
                       :socket-path path})))))

(defn server-args
  "Global tmux arguments for a server map."
  [{:keys [socket-name socket-path] :as server}]
  (when (and socket-name socket-path)
    (throw (ex-info "Pass :socket-name or :socket-path, not both" {:server server})))
  (let [config (if (contains? server :config)
                 (:config server)
                 (when (or socket-name socket-path) "/dev/null"))]
    (-> []
        (into (opt "-L" socket-name))
        (into (opt "-S" socket-path))
        (into (opt "-f" config)))))

(defn base-argv [server]
  (into [(or (:tmux server) "tmux")] (server-args server)))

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
    :babashka.tmux/no-server
    :babashka.tmux/error))

(defn no-server? [ex]
  (= :babashka.tmux/no-server (:type (ex-data ex))))

;;;; Running

(defn run
  "Run tmux with `args` against `server`. Every argument is escaped with
  `escape-arg` unless `:escape? false`; an argument that is exactly `;` is
  kept as a command separator. Returns stdout. Throws `ex-info` on a nonzero
  exit with `:type`, `:cmd`, `:exit`, `:out` and `:err`."
  ([server args] (run server args nil))
  ([server args {:keys [in escape?] :or {escape? true}}]
   (check-socket-path! server)
   (let [args (if escape?
                (mapv (fn [a] (let [a (str a)] (if (= ";" a) a (escape-arg a)))) args)
                (mapv str args))
         argv (into (base-argv server) args)
         opts (cond-> {:out :string :err :string :continue true}
                (some? in) (assoc :in in)
                (:env server) (assoc :env (:env server))
                (:extra-env server) (assoc :extra-env (:extra-env server)))
         {:keys [exit out err]} @(apply p/process opts argv)]
     (if (zero? exit)
       out
       (throw (ex-info (str "tmux: " (str/trim (str err)))
                       {:type (error-type err)
                        :cmd argv
                        :exit exit
                        :out out
                        :err err}))))))

;;;; Formats

(def separator
  "Field separator in format output. tmux rewrites tabs and control
  characters in format output, so this is printable."
  "|~bbtmux~|")

(defn coerce [kind ^String s]
  (case kind
    :int (when-not (str/blank? s) (parse-long (str/trim s)))
    :bool (= "1" s)
    :str (when-not (= "" s) s)
    s))

(defn format-string
  "A `-F` format string for `fields`, a seq of `[key format kind]`."
  [fields]
  (str/join separator (map second fields)))

(defn parse-line [fields line]
  (let [vals (str/split line (re-pattern (java.util.regex.Pattern/quote separator)) -1)]
    (into {} (map (fn [[k _ kind] v] [k (coerce kind (or v ""))]) fields vals))))

(defn parse-lines [fields out]
  (->> (str/split-lines (str out))
       (remove str/blank?)
       (mapv #(parse-line fields %))))

(defn select-fields
  "Field triples from `spec` (an ordered seq of triples) for the keys in
  `only` (all when nil), plus `extra`, a map of key to format string."
  [spec only extra]
  (let [only (when only (set only))
        unknown (when only (remove (set (map first spec)) only))]
    (when (seq unknown)
      (throw (ex-info (str "Unknown fields: " (str/join ", " unknown))
                      {:unknown (vec unknown) :known (mapv first spec)})))
    (-> (if only (filterv (comp only first) spec) (vec spec))
        (into (map (fn [[k f]] [k f :str])) extra))))

;;;; show-options and show-environment output

(defn unquote-value
  "Undo tmux's quoting of option values in `show-options` output."
  [^String v]
  (cond
    (and (>= (count v) 2) (str/starts-with? v "\"") (str/ends-with? v "\""))
    (-> (subs v 1 (dec (count v)))
        (str/replace #"\\(.)" "$1"))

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
                     (if (str/starts-with? line "-")
                       [(subs line 1) nil]
                       (let [i (str/index-of line "=")]
                         [(subs line 0 i) (subs line (inc i))])))))
        (str/split-lines (str out))))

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
