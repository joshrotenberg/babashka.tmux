(ns babashka.tmux.io
  "Pluggable input and output for a tmux pane.

  Output: a watcher runs sources that produce events for one pane, and feeds
  every event, in order, to handlers. A handler keeps state and may emit new
  events. Callers get events through an `:on-event` callback, read handler
  state with `state`, and block on it with `await` or `next-event`.

  Input: a strategy is a function that delivers text to a pane. `keys` and
  `paste` deliver text; `submit` and `sanitize` wrap another strategy.

  Events are maps with `:type`, `:pane` and `:at` (epoch ms). Built-in types:

  - `:screen` the visible screen changed: `:text`, `:lines`, `:cursor` `[x y]`,
    `:size` `[w h]`
  - `:tick` a poll found no change (lets time-based handlers fire)
  - `:output` raw text the pane's program wrote: `:text`
  - `:exit` the pane's program exited (`:status`, nil if unknown) or the pane
    is gone (`:gone? true`)

  Handlers add their own types, such as `:stable`, `:match` and `:changed`."
  (:refer-clojure :exclude [keys await])
  (:require [babashka.fs :as fs]
            [babashka.tmux :as tmux]
            [babashka.tmux.impl :as impl]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(set! *warn-on-reflection* true)

(defn- now [] (System/currentTimeMillis))

;;;; Sources

(defn- poll-loop
  "Run `step` every `interval-ms` on a daemon thread until the returned stop
  function is called or `step` returns ::stop."
  [interval-ms step]
  (let [running (volatile! true)
        t (Thread. ^Runnable
           (fn []
             (loop []
               (when @running
                 (when-not (= ::stop (step))
                   (Thread/sleep (long interval-ms))
                   (recur))))))]
    (.setDaemon t true)
    (.start t)
    (fn [] (vreset! running false))))

(def ^:private screen-fields
  [:cursor-x :cursor-y :width :height :dead? :dead-status])

(defn capture-source
  "Poll the pane's screen with `capture-pane`. Emits `:screen` when the text
  or cursor changed and `:tick` otherwise, and `:exit` once when the
  program exits (with `remain-on-exit`) or the pane is gone, then stops.

  Options: `:interval-ms` (default 100), and as `capture-pane`: `:escapes?`
  (keep text attributes), `:trailing-spaces?` (tmux trims them by default,
  so a prompt `\"$ \"` reads as `\"$\"`), `:start`, `:end`."
  ([] (capture-source nil))
  ([{:keys [interval-ms escapes? trailing-spaces? start end] :or {interval-ms 100}}]
   (fn [{:keys [server pane]} emit!]
     (let [prev (volatile! nil)
           gone (fn [] (emit! {:type :exit :gone? true :status nil}) ::stop)]
       (poll-loop
        interval-ms
        (fn []
          (if-let [info (tmux/pane server pane {:fields screen-fields})]
            (if-let [text (try (tmux/capture-pane server pane {:escapes? escapes? :trailing-spaces? trailing-spaces?
                                                               :start start :end end})
                               (catch clojure.lang.ExceptionInfo _ nil))]
              (let [cursor [(:cursor-x info) (:cursor-y info)]
                    snap [text cursor]]
                (if (= snap @prev)
                  (emit! {:type :tick})
                  (do (vreset! prev snap)
                      (emit! {:type :screen
                              :text text
                              :lines (str/split-lines text)
                              :cursor cursor
                              :size [(:width info) (:height info)]})))
                (when (:dead? info)
                  (emit! {:type :exit :status (:dead-status info)})
                  ::stop))
              (gone))
            (gone))))))))

(defn- complete-utf8-length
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

(defn pipe-source
  "Raw output of the pane's program through `pipe-pane`, written to a
  temporary file and read on an interval. Emits `:output`. Stopping the
  watcher stops the pipe and deletes the file.

  Only output written after the source starts is seen. Options:
  `:interval-ms` (default 50)."
  ([] (pipe-source nil))
  ([{:keys [interval-ms] :or {interval-ms 50}}]
   (fn [{:keys [server pane]} emit!]
     (let [f (str (fs/create-temp-file {:prefix "bbtmux-pipe-"}))
           _ (tmux/pipe-pane! server pane {:shell (str "cat >> " (impl/shell-quote f))})
           raf (java.io.RandomAccessFile. f "r")
           pending (volatile! (byte-array 0))
           stop-poll (poll-loop
                      interval-ms
                      (fn []
                        (let [len (.length raf)
                              pos (.getFilePointer raf)]
                          (when (> len pos)
                            (let [n (int (- len pos))
                                  old ^bytes @pending
                                  buf (byte-array (+ (alength old) n))]
                              (System/arraycopy old 0 buf 0 (alength old))
                              (.readFully raf buf (alength old) n)
                              (let [total (alength buf)
                                    k (complete-utf8-length buf total)]
                                (vreset! pending (java.util.Arrays/copyOfRange buf (int k) (int total)))
                                (when (pos? k)
                                  (emit! {:type :output :text (String. buf 0 (int k) "UTF-8")}))))))))]
       (fn []
         (stop-poll)
         (try (tmux/pipe-pane! server pane) (catch Exception _ nil))
         (.close raf)
         (fs/delete-if-exists f))))))

;;;; Handlers

(defn result
  "A handler result: the new state and any events to emit."
  [state & events]
  {:state state :emit (vec events)})

(defn handler
  "A handler from `init` (a value or a function of the watcher context) and
  `handle`, a function of `[state event]` returning `result`."
  [init handle]
  {:init (if (fn? init) init (constantly init)) :handle handle})

(defn compose
  "One handler that runs `handlers` as a pipeline. Each event goes to the
  first handler; what a handler emits is the input of the next; what the
  last one emits is emitted. The state is a vector of the handlers' states.
  Built-in handlers forward what they receive, so later handlers still see
  the original events."
  [& handlers]
  (let [handlers (vec handlers)]
    {:init (fn [ctx] (mapv #((:init %) ctx) handlers))
     :handle (fn [states event]
               (loop [i 0 states states events [event]]
                 (if (= i (count handlers))
                   {:state states :emit events}
                   (let [h (handlers i)
                         [s out] (reduce (fn [[s out] ev]
                                           (let [{s :state e :emit} ((:handle h) s ev)]
                                             [s (into out e)]))
                                         [(states i) []]
                                         events)]
                     (recur (inc i) (assoc states i s) out)))))}))

(def ^:private ansi-re
  ;; CSI; OSC (BEL or ST terminated); escapes with intermediate bytes, such
  ;; as charset selection ESC ( B; and other two-byte escapes.
  #"\u001b\[[0-?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)|\u001b[ -/]+[0-~]|\u001b[0-~]")

(defn strip-ansi-text [s]
  (str/replace s ansi-re ""))

(defn strip-ansi
  "Remove escape sequences from `:screen` and `:output` text."
  []
  (handler nil
           (fn [s ev]
             (result s (case (:type ev)
                         :screen (let [t (strip-ansi-text (:text ev))]
                                   (assoc ev :text t :lines (str/split-lines t)))
                         :output (update ev :text strip-ansi-text)
                         ev)))))

(defn diff
  "After each `:screen`, emit `:changed` with `:lines`, a vector of
  `[row text]` for rows that differ from the previous screen. State: the
  previous lines."
  []
  (handler nil
           (fn [prev ev]
             (if (= :screen (:type ev))
               (let [lines (:lines ev)
                     n (max (count lines) (count prev))
                     changed (vec (for [i (range n)
                                        :let [a (get prev i) b (get lines i)]
                                        :when (not= a b)]
                                    [i (or b "")]))]
                 (if (seq changed)
                   (result lines ev {:type :changed :pane (:pane ev) :at (:at ev) :lines changed})
                   (result lines ev)))
               (result prev ev)))))

(defn stable
  "Emit `:stable` once the screen has not changed for `:ms` (default 500).
  State: `{:changed-at ms :stable? bool}`. Needs `:tick` events, which
  `capture-source` emits."
  ([] (stable nil))
  ([{:keys [ms] :or {ms 500}}]
   (handler {:changed-at nil :stable? false}
            (fn [{:keys [changed-at stable?] :as s} ev]
              (case (:type ev)
                :screen (result {:changed-at (:at ev) :stable? false} ev)
                :tick (if (and changed-at (not stable?) (>= (- (:at ev) changed-at) ms))
                        (result (assoc s :stable? true) ev
                                {:type :stable :pane (:pane ev) :at (:at ev)})
                        (result s ev))
                (result s ev))))))

(defn- rule-match [rule text]
  (cond
    (instance? java.util.regex.Pattern rule) (re-find rule text)
    (string? rule) (when (str/includes? text rule) rule)
    (fn? rule) (rule text)
    :else (throw (ex-info "A rule is a regex, string or function" {:rule rule}))))

(defn matcher
  "Test named `rules` against each `:screen` text. A rule is a regex, a
  substring or a function of the text returning a truthy match. Emits
  `:match` (`:name`, `:match`) when a rule starts matching and `:unmatch`
  when it stops. State: `{:matches {name match}}` for rules matching the
  latest screen."
  [rules]
  (handler {:matches {}}
           (fn [{:keys [matches] :as s} ev]
             (if (= :screen (:type ev))
               (let [now-matches (into {} (keep (fn [[k r]] (when-let [m (rule-match r (:text ev))] [k m]))) rules)
                     base {:pane (:pane ev) :at (:at ev)}
                     started (for [[k m] now-matches :when (not (contains? matches k))]
                               (assoc base :type :match :name k :match m))
                     stopped (for [k (clojure.core/keys matches) :when (not (contains? now-matches k))]
                               (assoc base :type :unmatch :name k))]
                 (apply result (assoc s :matches now-matches) ev (concat started stopped)))
               (result s ev)))))

(defn recorder
  "Append every event to `path` as one EDN map per line, for fixtures and
  `replay`. Unlike the other handlers this has a side effect."
  [path]
  (handler nil
           (fn [s ev]
             (spit (str path) (str (pr-str ev) "\n") :append true)
             (result s ev))))

(defn read-events
  "Events from a file written by `recorder`."
  [path]
  (with-open [r (io/reader (str path))]
    (into [] (comp (remove str/blank?) (map edn/read-string)) (line-seq r))))

(defn replay
  "Run `handler` over `events` without tmux. Returns `{:state :emitted}`.
  `ctx` is passed to the handler's init."
  ([handler events] (replay handler events {}))
  ([handler events ctx]
   (reduce (fn [{:keys [state emitted]} ev]
             (let [{s :state e :emit} ((:handle handler) state ev)]
               {:state s :emitted (into emitted e)}))
           {:state ((:init handler) ctx) :emitted []}
           events)))

;;;; Watcher

(defn watch
  "Watch pane `pane` on `server`. Returns a watcher; stop it with `stop!`.

  Options:
  - `:sources` source functions, default `[(capture-source)]`
  - `:handlers` a map of key to handler
  - `:on-event` `(fn [handler-key event])` for every event a handler emits
  - `:on-error` `(fn [ex event])` when a handler or callback throws; the
    default prints to stderr. The watcher keeps running.

  Events from all sources are handled in order on one thread."
  [server pane {:keys [sources handlers on-event on-error]}]
  (let [ctx {:server server :pane pane}
        sources (or sources [(capture-source)])
        on-error (or on-error (fn [^Throwable e ev]
                                (binding [*out* *err*]
                                  (println "babashka.tmux.io handler error on" (:type ev) ":" (.getMessage e)))))
        states (atom (into {} (map (fn [[k h]] [k ((:init h) ctx)])) handlers))
        listeners (atom {})
        queue (LinkedBlockingQueue.)
        running (volatile! true)
        emit! (fn [ev] (.put queue (assoc ev :pane pane :at (or (:at ev) (now)))))
        dispatch (fn [ev]
                   (doseq [[k h] handlers]
                     (try
                       (let [{s :state out :emit} ((:handle h) (get @states k) ev)]
                         (swap! states assoc k s)
                         (doseq [e out]
                           (when on-event (on-event k e))
                           (doseq [l (vals @listeners)] (l k e))))
                       (catch Throwable e (on-error e ev)))))
        dispatcher (Thread. ^Runnable
                    (fn []
                      (loop []
                        (when @running
                          (when-let [ev (.poll queue 50 TimeUnit/MILLISECONDS)]
                            (dispatch ev))
                          (recur)))))
        _ (.setDaemon dispatcher true)
        _ (.start dispatcher)
        stops (mapv (fn [src] (src ctx emit!)) sources)]
    {:server server
     :pane pane
     :states states
     :listeners listeners
     :stop (fn []
             (doseq [s stops] (try (s) (catch Exception _ nil)))
             (vreset! running false))}))

(defn stop!
  "Stop the watcher's sources and dispatcher."
  [watcher]
  ((:stop watcher))
  nil)

(defn state
  "The current state of every handler, or of handler `k`."
  ([watcher] @(:states watcher))
  ([watcher k] (get @(:states watcher) k)))

(defn await
  "Block until `(pred (state watcher k))` is truthy and return that state.
  Throws `ex-info` with `:type :babashka.tmux.io/timeout` after
  `:timeout-ms` (default 10000)."
  ([watcher k pred] (await watcher k pred nil))
  ([watcher k pred {:keys [timeout-ms] :or {timeout-ms 10000}}]
   (let [p (promise)
         id (gensym "await")
         check (fn [s] (when (pred s) (deliver p s)))]
     (add-watch (:states watcher) id (fn [_ _ _ new] (check (get new k))))
     (try
       (check (state watcher k))
       (let [v (deref p timeout-ms ::timeout)]
         (if (= ::timeout v)
           (throw (ex-info (str "Timed out after " timeout-ms " ms waiting on handler " k)
                           {:type ::timeout :handler k :state (state watcher k)}))
           v))
       (finally (remove-watch (:states watcher) id))))))

(defn next-event
  "Block until handler `k` emits an event for which `(pred event)` is truthy
  and return it. Only events emitted after the call count. Throws like
  `await` on timeout."
  ([watcher k pred] (next-event watcher k pred nil))
  ([watcher k pred {:keys [timeout-ms] :or {timeout-ms 10000}}]
   (let [p (promise)
         id (gensym "next")]
     (swap! (:listeners watcher) assoc id (fn [hk ev] (when (and (= k hk) (pred ev)) (deliver p ev))))
     (try
       (let [v (deref p timeout-ms ::timeout)]
         (if (= ::timeout v)
           (throw (ex-info (str "Timed out after " timeout-ms " ms waiting for an event from " k)
                           {:type ::timeout :handler k}))
           v))
       (finally (swap! (:listeners watcher) dissoc id))))))

;;;; Input strategies

(defn send!
  "Deliver `text` to `pane` with `strategy` and return its result map."
  [server pane text strategy]
  (strategy server pane text))

(defn keys
  "Type `text` with `send-keys -l`. Options: `:chunk-size` (characters per
  call; default all at once) and `:delay-ms` between chunks."
  ([] (keys nil))
  ([{:keys [chunk-size delay-ms]}]
   (fn [server pane text]
     (let [chunks (if chunk-size
                    (map #(apply str %) (partition-all chunk-size text))
                    [text])]
       (doseq [[i c] (map-indexed vector chunks)]
         (when (and delay-ms (pos? i)) (Thread/sleep (long delay-ms)))
         (tmux/send-keys! server pane c {:literal? true})))
     {:status :sent})))

(def ^:private buffer-counter (atom 0))

(defn- buffer-name []
  (str "bbtmux-" (.pid (java.lang.ProcessHandle/current)) "-"
       (subs (str (random-uuid)) 0 8) "-" (swap! buffer-counter inc)))

(defn paste
  "Load `text` into a uniquely named buffer over stdin and paste it with
  `paste-buffer -d`. The buffer is deleted if the paste fails.

  Options: `:bracketed?` (default true; only takes effect when the program
  enabled bracketed paste) and `:keep-lf?` (default true; send LF rather
  than CR, so a line break is not taken as Enter).

  A failed load throws with `:status :not-sent`; a failed paste with
  `:status :indeterminate`, since part of the text may have arrived."
  ([] (paste nil))
  ([{:keys [bracketed? keep-lf?] :or {bracketed? true keep-lf? true}}]
   (fn [server pane text]
     (let [b (buffer-name)]
       (try
         (tmux/load-buffer! server text {:name b})
         (catch clojure.lang.ExceptionInfo e
           (throw (ex-info "load-buffer failed" {:status :not-sent} e))))
       (try
         (tmux/paste-buffer! server pane {:name b :bracketed? bracketed? :keep-lf? keep-lf? :delete? true})
         {:status :sent}
         (catch clojure.lang.ExceptionInfo e
           (try (tmux/delete-buffer! server {:name b}) (catch Exception _ nil))
           (throw (ex-info "paste-buffer failed" {:status :indeterminate} e))))))))

(defn sanitize
  "Wrap `strategy` so text is checked first. CRLF and CR become LF. Text
  with other control characters (below 0x20 except LF and tab, and 0x7f) is
  rejected with `:status :not-sent`, which also rejects the bracketed paste
  end sequence."
  [strategy]
  (fn [server pane text]
    (let [text (-> (str text) (str/replace "\r\n" "\n") (str/replace "\r" "\n"))
          bad (first (filter (fn [c] (let [i (int c)] (or (and (< i 0x20) (not= i 10) (not= i 9)) (= i 0x7f))))
                             text))]
      (if bad
        (throw (ex-info (format "Text contains control character 0x%02x" (int bad))
                        {:status :not-sent :char (int bad)}))
        (strategy server pane text)))))

(defn- wait-until [f timeout-ms interval-ms]
  (let [deadline (+ (now) timeout-ms)]
    (loop []
      (cond (f) true
            (> (now) deadline) false
            :else (do (Thread/sleep (long interval-ms)) (recur))))))

(defn submit
  "Wrap `strategy` so the text is submitted after it is delivered.

  Steps: deliver with `strategy`; if `:verify` is given, wait up to
  `:verify-timeout-ms` (default 5000) for `(verify server pane text)`; if
  `:guard` is given, check `(guard server pane)`; then send `:key` (default
  `\"Enter\"`) as its own call.

  Returns `{:status s}` where s is `:not-sent` (nothing was delivered),
  `:sent-not-submitted` (delivered; verify or guard failed, `:reason` says
  which), `:submitted`, or `:indeterminate` (a tmux call failed after text
  may have arrived). Exceptions are caught and reported this way, with the
  exception under `:ex`."
  ([strategy] (submit strategy nil))
  ([strategy {:keys [key verify verify-timeout-ms guard] :or {key "Enter" verify-timeout-ms 5000}}]
   (fn [server pane text]
     (let [delivered (try (strategy server pane text)
                          (catch clojure.lang.ExceptionInfo e
                            {:status (or (:status (ex-data e)) :indeterminate) :ex e}))]
       (cond
         (not= :sent (:status delivered)) delivered

         (and verify (not (wait-until #(verify server pane text) verify-timeout-ms 50)))
         {:status :sent-not-submitted :reason :verify}

         (and guard (not (guard server pane)))
         {:status :sent-not-submitted :reason :guard}

         :else
         (try
           (tmux/send-keys! server pane key)
           {:status :submitted}
           (catch clojure.lang.ExceptionInfo e
             {:status :indeterminate :ex e})))))))
