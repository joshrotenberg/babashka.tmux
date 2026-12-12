(ns babashka.tmux.control
  "A tmux control mode client (`tmux -C`).

  A connection is attached to one session. It runs commands over a single
  persistent process and reports notifications, including `%output` from the
  session's panes as it is written.

  ```clojure
  (def conn (control/connect srv {:session \"$0\"}))
  (control/command! conn [\"display-message\" \"-p\" \"#{session_name}\"])
  ;; run the whole babashka.tmux API over the connection
  (def srv* (control/server conn))
  (tmux/list-panes srv* {:all? true})
  (control/close! conn)
  ```"
  (:require [babashka.process :as p]
            [babashka.tmux.impl :as impl]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.concurrent LinkedBlockingQueue]))

(set! *warn-on-reflection* true)

;;;; Command lines

(defn quote-arg
  "Quote `s` for a tmux command line. Single quotes keep `$`, `~`, `#`,
  `{`, `;` and `\\` literal; an embedded `'` is written as `'\"'\"'`."
  [s]
  (str "'" (str/replace (str s) "'" "'\"'\"'") "'"))

(defn command-line
  "One command (a vector of arguments, the first the command name) as a
  control mode command line."
  [[cmd & args]]
  (when-not (impl/control-safe? (cons (str cmd) (map str args)))
    (throw (ex-info "Control mode arguments cannot contain LF, CR or NUL" {:args (vec (cons cmd args))})))
  (str/join " " (cons (if (re-matches #"[a-z][a-z-]*" (str cmd)) cmd (quote-arg cmd))
                      (map quote-arg args))))

(defn split-commands
  "Split `args` at `babashka.tmux.impl/sep` into a vector of commands."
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

(defn parse-notification
  "A notification line (read as ISO-8859-1) as a map with `:type` (the name
  as a keyword), `:args` (the remaining words) and `:line`. `%output` and
  `%extended-output` carry `:pane` and `:bytes` instead of `:args`."
  [^String line]
  (let [[_ name rest] (re-matches #"%([a-z-]+)(?: (.*))?" line)
        type (keyword name)]
    (case type
      :output
      (let [[_ pane value] (re-matches #"(%\d+) ?(.*)" (or rest ""))]
        {:type :output :pane pane :bytes (decode-output (or value ""))})

      :extended-output
      (let [[_ pane value] (re-matches #"(%\d+) .*? : (.*)" (or rest ""))]
        {:type :output :pane pane :bytes (decode-output (or value ""))})

      {:type type
       :args (if (str/blank? rest) [] (mapv latin1->utf8 (str/split rest #" ")))
       :line (latin1->utf8 line)})))

;;;; Connection

(defn- send-line!
  "Write `line` and queue a promise for its response, under the connection
  lock so responses match commands in order."
  [{:keys [^Object lock writer pending open]} line]
  (locking lock
    (when-not @open
      (throw (ex-info "Control connection is closed" {:type ::closed})))
    (let [p (promise)]
      (.put ^LinkedBlockingQueue pending p)
      (doto ^java.io.Writer writer (.write (str line "\n")) (.flush))
      p)))

(defn- run-one [conn cmd timeout-ms]
  (let [p (send-line! conn (command-line cmd))
        r (deref p timeout-ms ::timeout)]
    (cond
      (= ::timeout r)
      (throw (ex-info (str "Timed out after " timeout-ms " ms waiting for " (first cmd))
                      {:type ::timeout :cmd cmd}))

      (:closed? r)
      (throw (ex-info "Control connection closed before the command finished"
                      {:type ::closed :cmd cmd}))

      (:error? r)
      (let [err (str (str/join "\n" (:lines r)) "\n")]
        (throw (ex-info (str "tmux: " (str/trim err))
                        {:type :babashka.tmux/error :cmd cmd :exit 1 :out "" :err err})))

      :else
      (apply str (map #(str % "\n") (:lines r))))))

(defn- run-args
  "Run `args`, split at `babashka.tmux.impl/sep`, one command at a time."
  [conn args timeout-ms]
  (apply str (map #(run-one conn % timeout-ms) (split-commands args))))

(defn command!
  "Run `args` (a tmux command and its arguments, as strings) over the
  connection and return its output. `\";\"` arguments separate commands;
  they run one after another and their output is concatenated. Errors throw
  the same `ex-info` as `babashka.tmux` (`:type :babashka.tmux/error`).

  Options: `:timeout-ms` per command (default 30000)."
  ([conn args] (command! conn args nil))
  ([conn args {:keys [timeout-ms] :or {timeout-ms 30000}}]
   (run-args conn (impl/separators (mapv str args)) timeout-ms)))

(defn add-listener!
  "Call `(f notification)` for every notification. `%output` notifications
  have `:type :output`, `:pane` and `:text`. When the connection ends,
  listeners get `{:type :exit :reason r}`."
  [conn k f]
  (swap! (:listeners conn) assoc k f)
  conn)

(defn remove-listener! [conn k]
  (swap! (:listeners conn) dissoc k)
  conn)

(defn open?
  "True while the connection is attached."
  [conn]
  @(:open conn))

(defn- reader-loop
  [{:keys [^java.io.BufferedReader reader ^LinkedBlockingQueue pending listeners open ready done]}]
  (let [notify (fn [n] (doseq [f (vals @listeners)]
                         (try (f n) (catch Throwable _ nil))))
        carry (volatile! {})
        exit-reason (volatile! nil)]
    (loop [block nil]
      (if-let [line (.readLine reader)]
        (cond
          (and block (re-matches #"%(end|error) \d+ \d+ \d+" line))
          (let [[_ kind] (re-matches #"%(end|error) .*" line)]
            (if (= "1" (:flags block))
              (when-let [p (.poll pending)]
                (deliver p {:error? (= "error" kind) :lines (:lines block)}))
              ;; The attach command's own block. tmux exits after an error.
              (deliver ready (if (= "error" kind) (str/join "\n" (:lines block)) true)))
            (recur nil))

          block
          (recur (update block :lines conj (latin1->utf8 line)))

          (str/starts-with? line "%begin ")
          (let [[_ flags] (re-matches #"%begin \d+ \d+ (\d+)" line)]
            (recur {:flags flags :lines []}))

          (str/starts-with? line "%")
          (let [n (parse-notification line)]
            (case (:type n)
              :output (let [{:keys [pane bytes]} n
                            ^bytes bs (concat-bytes (get @carry pane (byte-array 0)) bytes)
                            k (impl/complete-utf8-length bs (alength bs))]
                        (vswap! carry assoc pane (java.util.Arrays/copyOfRange bs (int k) (alength bs)))
                        (when (pos? k)
                          (notify {:type :output :pane pane :text (String. bs 0 (int k) "UTF-8")})))
              :exit (vreset! exit-reason (str/join " " (:args n)))
              (notify n))
            (recur nil))

          :else (recur block))
        nil))
    (reset! open false)
    (deliver ready false)
    (loop []
      (when-let [p (.poll pending)]
        (deliver p {:closed? true})
        (recur)))
    (notify {:type :exit :reason @exit-reason})
    (deliver done true)))

(defn connect
  "Attach a control mode client to session `:session` (default: the most
  recent session) and return a connection.

  The client is attached with `ignore-size`, so it does not resize windows.
  Options: `:read-only?` (attach read-only), `:timeout-ms` (for the attach,
  default 5000)."
  ([server] (connect server nil))
  ([server {:keys [session read-only? timeout-ms] :or {timeout-ms 5000}}]
   (impl/check-socket-path! server)
   (let [argv (-> (impl/base-argv server)
                  (into ["-C" "attach-session" "-f" "ignore-size"])
                  (into (when read-only? ["-r"]))
                  (into (when session ["-t" (str session)])))
         proc (apply p/process
                     (cond-> {:in :stream :out :stream :err :string}
                       (:env server) (assoc :env (:env server))
                       (:extra-env server) (assoc :extra-env (:extra-env server)))
                     argv)
         conn {:server server
               :process proc
               :writer (io/writer (:in proc) :encoding "UTF-8")
               :reader (io/reader (:out proc) :encoding "ISO-8859-1")
               :lock (Object.)
               :pending (LinkedBlockingQueue.)
               :listeners (atom {})
               :open (atom true)
               :ready (promise)
               :done (promise)}
         conn (assoc conn :run (fn [args] (run-args conn args 30000)))
         t (Thread. ^Runnable (fn [] (reader-loop conn)))]
     (.setDaemon t true)
     (.start t)
     (let [ok (deref (:ready conn) timeout-ms ::timeout)]
       (when-not (true? ok)
         (p/destroy proc)
         (let [msg (cond (string? ok) ok
                         (= ::timeout ok) "timed out"
                         :else (str/trim (str (:err (deref proc 1000 nil)))))]
           (throw (ex-info (str "Control mode attach failed: " msg)
                           {:type ::attach-failed :cmd argv})))))
     conn)))

(defn close!
  "Detach the client and wait for it to exit and for listeners to get
  `:exit`."
  [conn]
  (try (.close ^java.io.Writer (:writer conn)) (catch Exception _ nil))
  (let [proc (:process conn)]
    (when (= ::timeout (deref proc 2000 ::timeout))
      (p/destroy proc)))
  (deref (:done conn) 2000 nil)
  nil)

(defn server
  "The connection's server map with `:control` set, so `babashka.tmux`
  functions called with it run over the connection."
  [conn]
  (assoc (:server conn) :control conn))

;;;; babashka.tmux.io source

(defn output-source
  "A `babashka.tmux.io` source that emits `:output` (`:text`) for the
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
