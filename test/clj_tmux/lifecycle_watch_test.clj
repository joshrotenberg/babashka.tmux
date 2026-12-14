(ns clj-tmux.lifecycle-watch-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.lifecycle :as life]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- finished? [watcher]
  (u/eventually #(not (.isAlive ^Thread (:worker watcher)))))

(defn- names [events]
  (mapv #(get-in % [:after :name]) (filter #(= :session-renamed (:type %)) @events)))

(deftest notification-driven
  (let [{s :session-id p :pane-id} (u/session! {:name "first" :window-name "main"})
        events (atom [])
        errors (atom [])
        gate (promise)
        output (promise)]
    (c/with-connection [conn *server* {:session s}]
      (c/add-listener! conn :output #(when (= p (:pane %)) (deliver output true)))
      (let [watcher (life/watch conn {:interval-ms nil
                                     :on-error #(swap! errors conj (ex-message %))
                                     :on-event (fn [event]
                                                 (swap! events conj event)
                                                 (when (= "second" (get-in event [:after :name]))
                                                   (deref gate 5000 nil)
                                                   (throw (ex-info "callback failed" {}))))})]
        (try
          (is (= "first" (get-in (life/state watcher) [:sessions s :name])))
          (t/rename-session! *server* s "second")
          (is (u/eventually #(= ["second"] (names events))))
          (testing "a slow handler does not block command replies or pane output"
            (t/send-keys! (c/server conn) p ["hello" "Enter"])
            (is (true? (deref output 2000 false)))
            (t/rename-session! *server* s "third")
            (deliver gate true))
          (is (u/eventually #(= ["second" "third"] (names events))))
          (is (= ["callback failed"] @errors))
          (finally
            (deliver gate true)
            (life/stop! watcher)
            (life/stop! watcher)))
        (is (finished? watcher))
        (is (= #{:output} (set (keys @(:listeners conn)))))
        (is (= "third" (t/query (c/server conn) p "#{session_name}")))))))

(deftest disconnect-and-resume
  (let [{s :session-id} (u/session! {:name "first" :window-name "main"})
        events (atom [])
        opts {:interval-ms nil :on-event #(swap! events conj %)}
        before (c/with-connection [conn *server* {:session s}]
                 (let [watcher (life/watch conn opts)]
                   (c/close! conn)
                   (is (finished? watcher))
                   (is (= [:disconnected] (mapv :type @events)))
                   (is (string? (:reason (first @events))))
                   (is (empty? @(:listeners conn)))
                   (life/state watcher)))]
    (is (t/server-running? *server*))
    (t/rename-session! *server* s "missed")
    (c/with-connection [conn *server* {:session s}]
      (let [watcher (life/watch conn (assoc opts :baseline before))]
        (is (u/eventually #(= ["missed"] (names events))))
        (t/kill-server! *server*)
        (is (finished? watcher))
        (is (= :disconnected (:type (last @events))))
        (is (not-any? #(= :server-stopped (:type %)) @events))
        (let [last-good (life/state watcher)]
          (is (= [:server-stopped] (mapv :type (t/diff-snapshots last-good (t/snapshot *server*)))))
          (reset! events [])
          (is (= s (:session-id (u/session! {:name "reused" :window-name "main"}))))
          (c/with-connection [next-conn *server* {:session s}]
            (let [next-watch (life/watch next-conn (assoc opts :baseline last-good))]
              (try
                (is (u/eventually #(= [:server-replaced] (mapv :type @events))))
                (is (= "reused" (get-in (life/state next-watch) [:sessions s :name])))
                (finally (life/stop! next-watch))))))))))

;; Control the notification/read interleaving without depending on tmux timing.
(defn- observer [] {:listeners (atom {}) :closed (promise)})

(defn- notify! [conn type]
  (doseq [listener (vals @(:listeners conn))]
    (listener {:type type})))

(deftest disconnect-during-refresh
  (u/session!)
  (let [a (t/snapshot *server*)
        conn (observer)
        started (promise)
        reads (atom 0)
        events (atom [])
        errors (atom [])]
    (with-redefs [t/snapshot (fn [_]
                               (if (= 1 (swap! reads inc))
                                 a
                                 (do (deliver started true)
                                     (deref (:closed conn) 5000 nil)
                                     (throw (ex-info "lost connection" {:type :babashka.tmux.control/closed})))))]
      (let [watcher (life/watch conn {:interval-ms nil
                                     :on-event #(swap! events conj %)
                                     :on-error #(swap! errors conj %)})]
        (try
          (life/resync! watcher)
          (is (true? (deref started 2000 false)))
          (dotimes [_ 50] (notify! conn :output))
          (is (empty? (:wake watcher)) "pane output does not queue a snapshot")
          (notify! conn :window-add)
          (deliver (:closed conn) "closed")
          (notify! conn :exit)
          (is (finished? watcher))
          (is (= 2 @reads))
          (is (= a (life/state watcher)))
          (is (= [:disconnected] (mapv :type @events)))
          (is (empty? @errors))
          (finally
            (deliver (:closed conn) "closed")
            (life/stop! watcher)))))))

(deftest coalescing-and-stop
  (let [{s :session-id} (u/session! {:name "old"})
        a (t/snapshot *server*)
        b (assoc-in a [:sessions s :name] "new")
        conn (observer)
        reads (atom 0)
        events (atom [])
        started (promise)
        release (promise)
        last-read (promise)
        finish (promise)]
    (with-redefs [t/snapshot (fn [_]
                               (case (swap! reads inc)
                                 1 (do (notify! conn :session-renamed) a)
                                 2 (do (deliver started true) (deref release 5000 nil) b)
                                 3 b
                                 4 (do (deliver last-read true) (deref finish 5000 nil) a)
                                 a))]
      (let [watcher (life/watch conn {:interval-ms nil :on-event #(swap! events conj %)})]
        (try
          (is (true? (deref started 2000 false)) "registered before the initial read")
          (dotimes [_ 50] (notify! conn :session-renamed))
          (deliver release true)
          (is (u/eventually #(= 3 @reads)))
          (is (= ["new"] (names events)))
          (life/resync! watcher)
          (is (true? (deref last-read 2000 false)))
          (life/stop! watcher)
          (deliver finish true)
          (is (finished? watcher))
          (is (= b (life/state watcher)))
          (is (= ["new"] (names events)))
          (finally
            (deliver release true)
            (deliver finish true)
            (life/stop! watcher)))))))

(deftest failed-reads-and-recovery
  (let [{s :session-id} (u/session! {:name "old"})
        a (t/snapshot *server*)
        b (assoc-in a [:sessions s :name] "new")
        sample (atom a)
        conn (observer)
        errors (atom [])
        events (atom [])
        opts {:interval-ms nil :on-error #(swap! errors conj (:type (ex-data %)))
              :on-event #(swap! events conj %)}]
    (with-redefs [t/snapshot (fn [_] @sample)]
      (is (thrown? clojure.lang.ExceptionInfo (life/watch conn {:interval-ms 0})))
      (is (thrown? clojure.lang.ExceptionInfo (life/watch conn {:baseline {}})))
      (is (empty? @(:listeners conn)))
      (let [watcher (life/watch conn opts)]
        (try
          (reset! sample (assoc a :links {}))
          (life/resync! watcher)
          (is (u/eventually #(= [:babashka.tmux/inconsistent-snapshot] @errors)))
          (reset! sample nil)
          (life/resync! watcher)
          (is (u/eventually #(= [:babashka.tmux/inconsistent-snapshot :babashka.tmux.lifecycle/unavailable] @errors)))
          (is (= a (life/state watcher)))
          (is (empty? @events))
          (reset! sample b)
          (life/resync! watcher)
          (is (u/eventually #(= ["new"] (names events))))
          (finally (life/stop! watcher)))
        (is (finished? watcher)))
      (testing "a periodic check recovers a change with no notification"
        (let [watcher (life/watch conn (assoc opts :interval-ms 25))]
          (try
            (reset! sample a)
            (is (u/eventually #(= ["new" "old"] (names events))))
            (finally (life/stop! watcher)))
          (is (finished? watcher)))))))
