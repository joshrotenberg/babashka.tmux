(ns clj-tmux.lifecycle
  "Observe tmux lifecycle changes over a borrowed control connection."
  (:require [clj-tmux.core :as tmux]
            [clj-tmux.control :as control])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(set! *warn-on-reflection* true)

(defn state
  "The last successfully reconciled snapshot, also available after stop."
  [watcher]
  (:snapshot @(:status watcher)))

(defn resync!
  "Request an asynchronous snapshot. Pending requests coalesce. Harmless
  after stop."
  [{:keys [^LinkedBlockingQueue wake]}]
  (.offer wake true)
  nil)

(defn stop!
  "Stop watching without closing the connection. Safe to repeat and to
  call from a callback. An in-flight read or callback may finish."
  [{:keys [conn key status] :as watcher}]
  (swap! status assoc :stopped? true)
  (control/remove-listener! conn key)
  (resync! watcher))

(defn- report! [on-error e]
  (try
    (if on-error
      (on-error e)
      (binding [*out* *err*]
        (println "tmux lifecycle watcher error" (ex-message e))))
    (catch Exception _ nil)))

(defn- read-state [conn]
  ;; Only an independent server lookup can confirm absence after a
  ;; disconnect. Never turn an unavailable control read into a nil baseline.
  (or (tmux/snapshot (control/server conn))
      (throw (ex-info "No snapshot from control connection" {:type :babashka.tmux.lifecycle/unavailable}))))

(defn- refresh! [{:keys [conn status]} on-error]
  (let [before @status]
    (when (and (not (:stopped? before)) (control/open? conn))
      (try
        (let [after (read-state conn)
              events (tmux/diff-snapshots (:snapshot before) after)]
          ;; Only this worker advances the snapshot. A concurrent stop
          ;; invalidates the read, including any events derived from it.
          (when (compare-and-set! status before (assoc before :snapshot after))
            events))
        (catch Exception e
          ;; The ordered exit notification reports a lost connection.
          (when (and (control/open? conn) (not (:stopped? @status)))
            (report! on-error e))
          nil)))))

(defn- run-watch [{:keys [status ^LinkedBlockingQueue wake exit] :as watcher}
                  {:keys [on-event on-error interval-ms] :or {interval-ms 1000}}
                  initial-events]
  (let [emit! (fn [event]
                (when on-event
                  (try (on-event event)
                       (catch Exception e (report! on-error e)))))]
    (try
      (loop [events initial-events]
        (doseq [event events :while (not (:stopped? @status))]
          (emit! event))
        (when-not (:stopped? @status)
          (if interval-ms
            (.poll wake (long interval-ms) TimeUnit/MILLISECONDS)
            (.take wake))
          (cond
            (:stopped? @status) nil
            (realized? exit) (emit! {:type :disconnected :reason (:reason @exit)})
            :else (recur (refresh! watcher on-error)))))
      (finally (stop! watcher)))))

(defn watch
  "Observe an open control connection. Returns a watcher for state,
  resync! and stop!. The initial read is synchronous. Options:

  - :on-event (fn [event]) receives diff-snapshots events on one worker,
    followed by :disconnected if the connection ends.
  - :baseline compares the first read to a previous snapshot on reconnect.
    Omit it to start silently.
  - :interval-ms checks for missed changes after this many idle milliseconds
    (default 1000, nil for notifications and manual resync only).
  - :on-error (fn [exception]) handles read and callback failures after
    startup. The default prints to stderr."
  ([conn] (watch conn {}))
  ([conn {:keys [interval-ms baseline] :as opts}]
   (when-not (or (nil? interval-ms) (pos-int? interval-ms))
     (throw (ex-info "Expected a positive :interval-ms or nil" {:type :babashka.tmux/invalid-argument :interval-ms interval-ms})))
   (let [key (gensym "lifecycle")
         exit (promise)
         watcher {:conn conn :key key :exit exit :status (atom {})
                  :wake (LinkedBlockingQueue. 1)}]
     ;; Register before reading. A change during the initial snapshot
     ;; leaves one wake-up pending, just as it does during later reads.
     (control/add-listener! conn key
                            (fn [{:keys [type] :as n}]
                              (when-not (= type :output)
                                (when (= type :exit) (deliver exit n))
                                (resync! watcher))))
     (try
       (let [initial (read-state conn)
             delta (tmux/diff-snapshots baseline initial)
             events (when (contains? opts :baseline) delta)
             worker (Thread. ^Runnable #(run-watch watcher opts events) "tmux-lifecycle")]
         (reset! (:status watcher) {:snapshot initial})
         (doto worker (.setDaemon true) (.start))
         (assoc watcher :worker worker))
       (catch Throwable e
         (stop! watcher)
         (throw e))))))
