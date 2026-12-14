(ns babashka.tmux.snapshot-test
  (:require [babashka.tmux :as t]
            [babashka.tmux.control :as c]
            [babashka.tmux.impl :as impl]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- read-both [conn]
  (mapv t/snapshot [*server* (c/server conn)]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest empty-test
  (is (nil? (t/snapshot *server*)))
  (is (false? (t/server-running? *server*)))
  (t/start-server! *server*)
  (is (= {:server (t/server-info *server*) :sessions {} :windows {} :panes {}
          :links {} :clients {} :attachments {}}
         (t/snapshot *server*)))
  (testing "losing the last session disconnects the observer but leaves an empty server"
    (let [{a :session-id} (u/session!)
          conn (c/connect *server* {:session a})]
      (try
        (t/kill-session! *server* a)
        (is (u/eventually #(not (c/open? conn))))
        (is (= ::c/closed (:type (failure #(t/snapshot (c/server conn))))))
        (is (= {} (:sessions (t/snapshot *server*))))
        (finally (c/close! conn))))))

(deftest duplicate-links-test
  (let [{a :session-id w :window-id p :pane-id} (u/session!)
        {b :session-id} (u/session!)
        conn (c/connect *server* {:session b})]
    (try
      (t/link-window! *server* w (str b ":3"))
      (t/link-window! *server* w (str b ":7"))
      (let [before (read-both conn)]
        (is (= 4 (count (t/list-panes *server* {:all? true}))))
        (doseq [{:keys [windows panes links clients attachments]} before]
          (is (= 2 (count windows) (count panes)))
          (is (= 4 (count links)))
          (is (= {:session-id b :index 3 :window-id w :active? false} (get links [b 3])))
          (is (= {:session-id b :index 7 :window-id w :active? true} (get links [b 7])))
          (is (= w (:window-id (get panes p))))
          (is (not (contains? (get panes p) :session-id)))
          (is (empty? (select-keys (get windows w) [:session-id :index :active?])))
          (is (= 1 (count clients)))
          (let [[id client] (first clients)]
            (is (= [(:name client) (:pid client) (:created client)] id))
            (is (every? some? id))
            (is (not (contains? client :session)))
            (is (= {:session-id b :index 7 :window-id w :pane-id p} (get attachments id)))))
        (t/select-window! *server* (str b ":3"))
        (doseq [s (read-both conn)]
          (is (true? (get-in s [:links [b 3] :active?])))
          (is (false? (get-in s [:links [b 7] :active?])))
          (is (= 3 (:index (first (vals (:attachments s)))))))
        (t/switch-client! (c/server conn) a)
        (doseq [[old new] (map vector before (read-both conn))]
          (is (= (keys (:clients old)) (keys (:clients new))))
          (is (= a (:session-id (first (vals (:attachments new)))))))
        (c/close! conn)
        (t/kill-server! *server*)
        (testing "the original data remains traversable after shutdown"
          (doseq [s before]
            (let [link (get-in s [:links [b 7]])]
              (is (:active? link))
              (is (= w (:id (get-in s [:windows (:window-id link)]))))))))
      (finally (c/close! conn)))))

(deftest group-and-move-test
  (let [{a :session-id w :window-id} (u/session! {:name "a"})
        {b :session-id} (t/new-session! *server* {:name "b" :group a})
        {other :session-id} (u/session! {:name "other"})
        {moving :window-id p :pane-id} (t/new-window! *server* {:target a :cmd ["cat"]})
        conn (c/connect *server* {:session a})]
    (try
      (t/select-window! *server* (str b ":1"))
      (doseq [s (read-both conn)]
        (is (= w (get-in s [:links [b 0] :window-id])))
        (is (true? (get-in s [:links [a 0] :active?])))
        (is (true? (get-in s [:links [b 1] :active?])))
        (is (= 3 (count (:panes s)))))
      (t/move-window! *server* (str a ":1") (str other ":5"))
      (doseq [s (read-both conn)]
        (is (nil? (get-in s [:links [a 1]])))
        (is (nil? (get-in s [:links [b 1]])))
        (is (= moving (get-in s [:links [other 5] :window-id])))
        (is (= moving (get-in s [:panes p :window-id]))))
      (finally (c/close! conn)))))

(deftest client-views-test
  (let [{a :session-id p :pane-id} (u/session!)
        {b :session-id w :window-id} (u/session!)
        observer (c/connect *server* {:session a})]
    (try
      (let [other (c/connect *server* {:session b})]
        (try
          (doseq [s (read-both observer)]
            (is (= 2 (count (:clients s))))
            (is (= #{a b} (set (map :session-id (vals (:attachments s)))))))
          (let [{moved :pane-id} (t/split-window! *server* p {:cmd ["cat"]})]
            (t/move-pane! *server* moved w)
            (t/select-pane! *server* moved)
            (doseq [s (read-both observer)]
              (is (= w (get-in s [:panes moved :window-id])))
              (is (= #{p moved} (set (map :pane-id (vals (:attachments s))))))))
          (finally (c/close! other))))
      (finally (c/close! observer)))))

(deftest bounded-reads-test
  (let [{a :session-id} (u/session!)
        conn (c/connect *server* {:session a})
        run impl/run
        calls (atom [])
        measure (fn [srv]
                  (reset! calls [])
                  (with-redefs [impl/run (fn [s args & [opts]]
                                           (swap! calls conj (first args))
                                           (run s args opts))]
                    (t/snapshot srv))
                  @calls)]
    (try
      (doseq [srv [*server* (c/server conn)]]
        (let [before (measure srv)]
          (dotimes [_ 3] (t/new-window! srv {:target a :cmd ["cat"]}))
          (is (<= (count before) 6))
          (is (= before (measure srv)))))
      (finally (c/close! conn)))))

(deftest restart-test
  (let [sample (fn []
                 (let [{a :session-id} (u/session!)
                       conn (c/connect *server* {:session a})]
                   (try (read-both conn) (finally (c/close! conn)))))
        before (sample)]
    (t/kill-server! *server*)
    (doseq [[old new] (map vector before (sample))]
      (is (= (keys (:panes old)) (keys (:panes new))))
      (is (not= (:server old) (:server new))))))

(deftest inconsistent-reads-test
  (let [{a :session-id} (u/session!)
        conn (c/connect *server* {:session a})]
    (try
      (doseq [srv [*server* (c/server conn)]]
        (let [e (with-redefs [t/list-windows (constantly [])]
                  (failure #(t/snapshot srv)))]
          (is (= :babashka.tmux/inconsistent-snapshot (:type e)))
          (is (= :missing-link (:reason e))))
        (with-redefs [t/list-panes (constantly [])]
          (is (= :missing-pane (:reason (failure #(t/snapshot srv))))))
        (with-redefs [t/list-clients (constantly [])]
          (is (= :count-mismatch (:reason (failure #(t/snapshot srv))))))
        (with-redefs [t/list-windows (fn [& _] (throw (ex-info "timeout" {:type :timeout})))]
          (is (= :timeout (:type (failure #(t/snapshot srv)))))))
      (finally (c/close! conn)))
    (testing "restart between list calls with reused IDs"
      (let [list-sessions t/list-sessions]
        (with-redefs [t/list-sessions (fn [srv]
                                        (let [rows (list-sessions srv nil)]
                                          (t/kill-server! srv)
                                          (u/session!)
                                          rows))]
          (is (= :server-changed (:reason (failure #(t/snapshot *server*))))))))))

(deftest disappearing-session-test
  (t/start-server! *server*)
  (let [{a :session-id} (u/session!)
        list-sessions t/list-sessions]
    (with-redefs [t/list-sessions (fn [srv]
                                    (let [rows (list-sessions srv nil)]
                                      (t/kill-session! srv a)
                                      rows))]
      (let [e (failure #(t/snapshot *server*))]
        (is (= :babashka.tmux/inconsistent-snapshot (:type e)))
        (is (#{:target-lost :count-mismatch} (:reason e)))))
    (is (= {} (:sessions (t/snapshot *server*))))))
