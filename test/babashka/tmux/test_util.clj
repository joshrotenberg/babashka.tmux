(ns babashka.tmux.test-util
  (:require [babashka.tmux :as t]))

(def ^:dynamic *server* nil)

(defn new-server []
  {:socket-name (str "bbtmux-test-" (subs (str (random-uuid)) 0 8))})

(defn with-server
  "Fixture: bind *server* to a fresh private server and kill it afterwards."
  [f]
  (let [server (new-server)]
    (binding [*server* server]
      (try (f) (finally (t/kill-server! server))))))

(defn eventually
  "Call `f` until it returns a truthy value or `timeout-ms` passes. Returns
  the last value."
  ([f] (eventually f 3000))
  ([f timeout-ms]
   (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
     (loop []
       (let [v (f)]
         (if (or v (> (System/currentTimeMillis) deadline))
           v
           (do (Thread/sleep 25) (recur))))))))

(defn screen-contains? [server target s]
  (eventually #(.contains ^String (t/capture-pane server target) ^String s)))

(defn session!
  "A session running `cat`, 80x24. Returns the created ids."
  ([] (session! {}))
  ([opts]
   (t/new-session! *server* (merge {:cmd ["cat"] :width 80 :height 24} opts))))

(defn attach-terminal! [outer srv session]
  ;; The outer pane is a real pseudo-terminal, independent of the test
  ;; runner's stdin. Explicitly target the inner server's private socket.
  (:pane-id (t/new-session! outer
                            {:cmd ["env" "TMUX=" "TMUX_PANE=" "TERM=xterm-256color"
                                   "tmux" "-u" "-S" (:socket-path srv) "-f" "/dev/null"
                                   "attach-session" "-t" session]})))
