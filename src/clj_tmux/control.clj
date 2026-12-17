(ns clj-tmux.control
  "A tmux control mode client (`tmux -C`).

  A connection is attached to one session. It runs commands over a single
  persistent process and reports notifications, including `%output` from the
  session's panes as it is written.

  ```clojure
  (def conn (control/connect srv {:session \"$0\"}))
  (control/command! conn [\"display-message\" \"-p\" \"#{session_name}\"])
  ;; run the whole clj-tmux.core API over the connection
  (def srv* (control/server conn))
  (tmux/list-panes srv* {:all? true})
  (control/close! conn)
  ```"
  (:require [babashka.process :as p]
            [clj-tmux.core :as tmux]
            [clj-tmux.impl :as impl]
            [clj-tmux.impl.scope :as scope]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.concurrent LinkedBlockingQueue]))

(set! *warn-on-reflection* true)

;;;; Command lines

(defn quote-arg
  "Quote `s` for a tmux command line. Single quotes keep `$`, `~`, `#`,
  `{`, `;` and `\\` literal; an embedded `'` is written as `'\"'\"'`."
  [s]
  (impl/quote-arg s))

(defn command-line
  "One command (a vector of arguments, the first the command name) as a
  control mode command line."
  [argv]
  (impl/command-line argv))

(defn split-commands
  "Split `args` at `clj-tmux.impl/sep` into a vector of commands."
  [args]
  (->> (partition-by #(= impl/sep %) args)
       (remove #(every? #{impl/sep} %))
       (mapv vec)))

;;;; Output decoding

(defn- latin1->utf8 ^String [^String s]
  (String. (.getBytes s "ISO-8859-1") "UTF-8"))

(defn decode-output
  "The bytes of a `%output` value: `\\ooo` octal escapes become bytes, every
  other character is one byte. `s` must be read as ISO-8859-1."
  ^bytes [^String s]
  (let [out (java.io.ByteArrayOutputStream. (count s))
        n (count s)]
    (loop [i 0]
      (when (< i n)
        (let [c (.charAt s i)]
          (if (and (= c \\) (<= (+ i 4) n)
                   (re-matches #"[0-7]{3}" (subs s (inc i) (+ i 4))))
            (do (.write out (Integer/parseInt (subs s (inc i) (+ i 4)) 8))
                (recur (+ i 4)))
            (do (.write out (bit-and (int c) 0xff))
                (recur (inc i)))))))
    (.toByteArray out)))

(defn- concat-bytes ^bytes [^bytes a ^bytes b]
  (let [r (byte-array (+ (alength a) (alength b)))]
    (System/arraycopy a 0 r 0 (alength a))
    (System/arraycopy b 0 r (alength a) (alength b))
    r))

;;;; Notifications

(defn- subscription-fields [line]
  ;; Only the first separator belongs to the protocol. The value may
  ;; itself be empty, begin or end with spaces, or contain " : ".
  (when-let [[_ name session window index pane value]
             (re-matches #"(?s)%subscription-changed (\S+) (\$\d+) (@\d+|-) (\d+|-) (%\d+|-) : (.*)" line)]
    {:name name :session-id session
     :window-id (when-not (= "-" window) window)
     :window-index (parse-long index)
     :pane-id (when-not (= "-" pane) pane)
     :value value}))

(defn parse-notification
  "A notification line (read as ISO-8859-1) as a map with `:type` (the name
  as a keyword), `:args` (the remaining words) and `:line`. `%output` and
  `%extended-output` carry `:pane` and `:bytes` instead of `:args`.
  `%message` adds the untrimmed `:text` as printed by tmux.
  `%subscription-changed` adds `:name`, `:session-id`, `:window-id`,
  `:window-index`, `:pane-id` and the untrimmed `:value`."
  [^String line]
  (let [[_ name rest] (re-matches #"(?s)%([a-z-]+)(?: (.*))?" line)
        type (keyword name)]
    (case type
      :output
      (let [[_ pane value] (re-matches #"(%\d+) ?(.*)" (or rest ""))]
        {:type :output :pane pane :bytes (decode-output (or value ""))})

      :extended-output
      (let [[_ pane value] (re-matches #"(%\d+) .*? : (.*)" (or rest ""))]
        {:type :output :pane pane :bytes (decode-output (or value ""))})

      (let [text (latin1->utf8 line)]
        (cond-> {:type type
                 :args (if (str/blank? rest) [] (str/split (latin1->utf8 rest) #" "))
                 :line text}
          (= type :message) (assoc :text (latin1->utf8 (or rest "")))
          (= type :subscription-changed) (merge (subscription-fields text)))))))

;;;; Connection

(defn open?
  "True while the connection is attached and accepting commands."
  [conn]
  (not (realized? (:closed conn))))

(defn- finish-pending!
  "Stop accepting commands and release waiters, even if the client has
  not exited yet. Preserve the first shutdown reason for the reader."
  [{:keys [^LinkedBlockingQueue pending closed]} reason]
  (locking pending
    (deliver closed reason)
    (loop []
      (when-let [p (.poll pending)]
        (deliver p {:closed? true})
        (recur)))))

(defn- send-line!
  "Serialize writers so responses match commands in order. Keep the pending
  queue lock separate so a stalled write cannot block the reply reader."
  [{:keys [^Object lock writer ^LinkedBlockingQueue pending process] :as conn} line]
  (locking lock
    (let [p (promise)]
      (locking pending
        (when-not (open? conn)
          (throw (ex-info "Control connection is closed" {:type :babashka.tmux.control/closed})))
        (.add pending p))
      (try
        (doto ^java.io.Writer writer (.write (str line "\n")) (.flush))
        (catch java.io.IOException e
          ;; A partial write leaves the response order unknowable.
          (finish-pending! conn "Control connection write failed")
          (p/destroy process)
          (throw (ex-info "Control connection write failed" {:type :babashka.tmux.control/closed} e))))
      p)))

(defn- run-one [conn cmd timeout-ms]
  (let [p (send-line! conn (command-line cmd))
        r (deref p timeout-ms ::timeout)]
    (cond
      (= ::timeout r)
      (throw (ex-info (str "Timed out after " timeout-ms " ms waiting for " (first cmd))
                      {:type :babashka.tmux.control/timeout :cmd cmd :timeout-ms timeout-ms}))

      (:closed? r)
      (throw (ex-info "Control connection closed before the command finished"
                      {:type :babashka.tmux.control/closed :cmd cmd}))

      (:error? r)
      (let [err (str (str/join "\n" (:lines r)) "\n")]
        (throw (ex-info (str "tmux: " (str/trim err))
                        {:type :babashka.tmux/error :cmd cmd :exit 1 :out "" :err err})))

      :else
      (apply str (map #(str % "\n") (:lines r))))))

(defn- run-args
  "Run `args`, split at `clj-tmux.impl/sep`, one command at a time."
  [conn args timeout-ms]
  (apply str
         (for [cmd (split-commands args)]
           ;; A nested command can emit its own reply block, which would
           ;; otherwise consume the next concurrent caller's promise.
           (if (#{"source-file" "source" "if-shell" "if" "run-shell" "run"} (first cmd))
             (do
               (when-not (open? conn)
                 (throw (ex-info "Control connection is closed" {:type :babashka.tmux.control/closed})))
               (impl/run (dissoc (:server conn) :control) cmd {:timeout-ms timeout-ms}))
             (run-one conn cmd timeout-ms)))))

(defn command!
  "Run `args` (a tmux command and its arguments, as strings) over the
  connection and return its output. `\";\"` arguments separate commands;
  they run one after another and their output is concatenated. Errors throw
  the same `ex-info` as `clj-tmux.core` (`:type :babashka.tmux/error`).

  `source-file`, `if-shell`, `run-shell` and their aliases use a separate client
  because nested commands generate extra reply blocks. Supply explicit
  targets when the client context matters. Options: `:timeout-ms` per command
  (default 30000)."
  ([conn args] (command! conn args nil))
  ([conn args {:keys [timeout-ms] :or {timeout-ms 30000}}]
   (impl/check-timeout! timeout-ms)
   (run-args conn (impl/separators (impl/checked-argv (mapv str args))) timeout-ms)))

(defn add-listener!
  "Call `(f notification)` for every notification. `%output` notifications
  have `:type :output`, `:pane` and `:text`. When the connection ends,
  listeners get `{:type :exit :reason r}`. Callbacks run in order on a
  separate thread and may issue commands on the same connection."
  [conn k f]
  (swap! (:listeners conn) assoc k f)
  conn)

(defn remove-listener! [conn k]
  (swap! (:listeners conn) dissoc k)
  conn)

(defn- dispatch-loop
  [{:keys [^LinkedBlockingQueue notifications done]}]
  (try
    (loop []
      (let [[listeners event] (.take notifications)]
        (doseq [f (vals listeners)]
          (try (f event) (catch Throwable _ nil)))
        (when-not (= :exit (:type event)) (recur))))
    (finally (deliver done true))))

(defn- protocol-line-reader
  "Return a function that reads LF-delimited control lines. BufferedReader's
  readLine would also consume CR, which can be part of a format value."
  [^java.io.Reader reader]
  (let [buf (char-array 8192)
        pending (StringBuilder.)]
    (fn []
      (loop [start 0]
        (let [end (.indexOf pending "\n" (int start))]
          (if (neg? end)
            (let [offset (.length pending)
                  n (.read reader buf)]
              ;; EOF during a line is a disconnect, not a complete reply.
              (when (pos? n)
                (.append pending buf 0 n)
                (recur offset)))
            (let [line (.substring pending 0 end)]
              (.delete pending 0 (inc end))
              line)))))))

(defn- read-responses
  [{:keys [reader ^LinkedBlockingQueue pending
           ^LinkedBlockingQueue notifications listeners ready]}]
  (let [next-line (protocol-line-reader reader)
        notify (fn [n]
                 ;; Snapshot listeners on receipt. Reserve the last queue slot
                 ;; for :exit. Blocking here could deadlock a listener's query.
                 (let [fs @listeners]
                   (when (seq fs)
                     (when (= 1 (.remainingCapacity notifications))
                       (throw (ex-info "Control notification queue full" {})))
                     (.add notifications [fs n]))))
        carry (volatile! {})]
    (loop [block nil]
      (when-let [line (next-line)]
        (cond
          ;; Pane content can look like a guard. Match the opening timestamp,
          ;; command number and flags before ending the response.
          (and block (or (= line (:end block)) (= line (:error block))))
          (let [error? (= line (:error block))]
            (if (= "1" (:flags block))
              (locking pending
                (when-let [p (.poll pending)]
                  (deliver p {:error? error? :lines (:lines block)})))
              ;; The attach command's own block. tmux exits after an error.
              (deliver ready (if error? (str/join "\n" (:lines block)) true)))
            (recur nil))

          block
          (recur (update block :lines conj (latin1->utf8 line)))

          (str/starts-with? line "%begin ")
          (let [[_ guard flags] (re-matches #"%begin (\d+ \d+ (\d+))" line)]
            (recur {:flags flags :lines []
                    :end (str "%end " guard) :error (str "%error " guard)}))

          (str/starts-with? line "%")
          (let [n (parse-notification line)]
            (if (= :exit (:type n))
              (str/join " " (:args n))
              (do
                (if (= :output (:type n))
                  (let [{:keys [pane bytes]} n
                        ^bytes bs (concat-bytes (get @carry pane (byte-array 0)) bytes)
                        k (impl/complete-utf8-length bs (alength bs))]
                    (if (= k (alength bs))
                      (vswap! carry dissoc pane)
                      (vswap! carry assoc pane (java.util.Arrays/copyOfRange bs (int k) (alength bs))))
                    (when (pos? k)
                      (notify {:type :output :pane pane :text (String. bs 0 (int k) "UTF-8")})))
                  (notify n))
                (recur nil))))

          :else (recur block))))))

(defn- reader-loop
  [{:keys [^LinkedBlockingQueue notifications listeners process closed ready] :as conn}]
  (try
    (let [reason (read-responses conn)]
      (finish-pending! conn (cond (nil? reason) "Control client reached EOF"
                                  (str/blank? reason) "Control client exited"
                                  :else reason)))
    (catch Exception e
      (finish-pending! conn (or (ex-message e) "Control connection read failed"))
      (when process (p/destroy process)))
    (finally
      (deliver ready false)
      ;; Only the reader can enqueue :exit, after all earlier notifications.
      (.add notifications [@listeners {:type :exit :reason @closed}]))))

(defn connect
  "Attach a control mode client to session `:session` (default: the most
  recent session) and return a connection.

  The client is attached with `ignore-size`, so it does not resize windows.
  Options: `:read-only?` (attach read-only), `:timeout-ms` (for the attach,
  default 5000), `:notification-limit` (queued events, default 4096).
  If listeners fall behind this limit, disconnect and report why via :exit."
  ([server] (connect server nil))
  ([server {:keys [session read-only? timeout-ms notification-limit]
            :or {timeout-ms 5000 notification-limit 4096}}]
   (when-not (and (pos-int? notification-limit) (< notification-limit Integer/MAX_VALUE))
     (throw (ex-info "Invalid notification limit" {:type :babashka.tmux/invalid-argument :notification-limit notification-limit})))
   (impl/check-timeout! timeout-ms)
   (impl/check-socket-path! server)
   (let [argv (-> (impl/base-argv server)
                  (into ["-C" "attach-session" "-f" "ignore-size"])
                  (into (when read-only? ["-r"]))
                  (into (when session ["-t" (str session)])))
         proc (apply p/process
                     (cond-> {:in :stream :out :stream :err :string}
                       (:env server) (assoc :env (:env server))
                       (:extra-env server) (assoc :extra-env (:extra-env server)))
                     (impl/checked-argv argv))
         conn {:server server
               :process proc
               :writer (io/writer (:in proc) :encoding "UTF-8")
               :reader (io/reader (:out proc) :encoding "ISO-8859-1")
               :lock (Object.)
               :pending (LinkedBlockingQueue.)
               :notifications (LinkedBlockingQueue. (int (inc notification-limit)))
               :listeners (atom {})
               :closed (promise)
               :ready (promise)
               :done (promise)}
         dispatcher (Thread. ^Runnable (fn [] (dispatch-loop conn)) "tmux-notifications")
         conn (assoc conn :dispatcher dispatcher
                     :run (fn [args timeout] (run-args conn args (or timeout 30000))))
         reader (Thread. ^Runnable (fn [] (reader-loop conn)) "tmux-reader")]
     (doto dispatcher (.setDaemon true) (.start))
     (doto reader (.setDaemon true) (.start))
     (let [ok (deref (:ready conn) timeout-ms ::timeout)]
       (when-not (true? ok)
         (p/destroy proc)
         (let [msg (cond (string? ok) ok
                         (= ::timeout ok) "timed out"
                         :else (str/trim (str (:err (deref proc 1000 nil)))))]
           (throw (ex-info (str "Control mode attach failed: "
                                (if (str/blank? msg) "client exited before the attach response" msg))
                           {:type :babashka.tmux.control/attach-failed :cmd argv})))))
     conn)))

(defn close!
  "Fail pending commands and detach the client. Safe to repeat. Wait up
  to two seconds for client exit and, outside callbacks, up to two more
  seconds for listeners to receive `:exit`."
  [conn]
  (finish-pending! conn "Control connection closed")
  (try (.close ^java.io.Writer (:writer conn)) (catch Exception _ nil))
  (let [proc (:process conn)]
    (when (= ::timeout (deref proc 2000 ::timeout))
      (p/destroy proc)))
  (when-not (identical? (:dispatcher conn) (Thread/currentThread))
    (deref (:done conn) 2000 nil))
  nil)

(defmacro with-connection
  "Bind a new control client for the body, then close just that client.
  Use [conn server] or [conn server opts] with the options of connect.
  The server and its sessions remain owned by the caller."
  [bindings & body]
  (when-not (and (vector? bindings) (<= 2 (count bindings) 3))
    (throw (IllegalArgumentException. "Expected [conn server] or [conn server opts]")))
  (let [[conn server opts] bindings]
    `(let [client# (connect ~server ~opts)]
       (scope/with-cleanup (fn [] (let [~conn client#] ~@body)) #(close! client#)))))

(defn server
  "The connection's server map with `:control` set, so `clj-tmux.core`
  functions called with it run over the connection."
  [conn]
  (assoc (:server conn) :control conn))

;;;; Format subscriptions

(defn- subscription! [conn name suffix]
  (when-not (and (string? name) (re-matches #"[A-Za-z0-9_.-]+" name))
    (throw (ex-info "Expected a subscription name using letters, digits, _, . or -"
                    {:type :babashka.tmux.control/invalid-subscription :name name})))
  (when-not (tmux/supports-flag? (server conn) :refresh-client "-B")
    (throw (ex-info "tmux format subscriptions require refresh-client -B"
                    {:type :babashka.tmux.control/unsupported :command "refresh-client" :flag "-B"})))
  (command! conn ["refresh-client" "-B" (str name suffix)])
  nil)

(defn subscribe!
  "Watch a single-line tmux format on this connection. Target the attached
  session (default), :panes or :windows in that session, or a pane or
  window ID. Reusing a name replaces its subscription. Listeners receive
  :subscription-changed events as tmux samples values about once a second."
  ([conn name format] (subscribe! conn name :session format))
  ([conn name target format]
   (when-not (and (string? format) (impl/control-safe? [format]))
     (throw (ex-info "Expected a single-line subscription format without NUL"
                     {:type :babashka.tmux.control/invalid-subscription :name name})))
   (let [what (case target
                :session ""
                :panes "%*"
                :windows "@*"
                (if (and (string? target) (re-matches #"[@%]\d+" target))
                  target
                  (throw (ex-info "Expected :session, :panes, :windows or a pane or window ID"
                                  {:type :babashka.tmux.control/invalid-subscription :target target}))))]
     (subscription! conn name (str ":" what ":" format)))))

(defn unsubscribe!
  "Remove a named format subscription from this connection. Already queued
  notifications may still arrive. Removing a missing name is harmless."
  [conn name]
  (subscription! conn name ""))

;;;; clj-tmux.io source

(defn output-source
  "A `clj-tmux.io` source that emits `:output` (`:text`) for the
  watched pane from the connection's `%output` notifications, and
  `{:type :disconnected :reason r}` when the connection ends. The pane must
  be in the connection's session."
  [conn]
  (fn [{:keys [pane]} emit!]
    (let [k (gensym "output-source")]
      (add-listener! conn k (fn [n]
                              (case (:type n)
                                :output (when (= pane (:pane n)) (emit! {:type :output :text (:text n)}))
                                :exit (emit! {:type :disconnected :reason (:reason n)})
                                nil)))
      (fn [] (remove-listener! conn k)))))
