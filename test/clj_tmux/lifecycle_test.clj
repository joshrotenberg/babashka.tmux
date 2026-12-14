(ns clj-tmux.lifecycle-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- events [before after]
  (mapv (juxt :type :id) (t/diff-snapshots before after)))

(defn- failure [before after]
  (try (t/diff-snapshots before after)
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest server-boundaries
  (is (= [] (t/diff-snapshots nil nil)))
  (u/session!)
  (let [a (t/snapshot *server*)]
    (t/kill-server! *server*)
    (is (nil? (t/snapshot *server*)))
    (u/session!)
    (let [b (t/snapshot *server*)]
      (is (= (keys (:panes a)) (keys (:panes b))))
      (doseq [[from to type] [[nil a :server-started] [a nil :server-stopped] [a b :server-replaced]]]
        (is (= [{:type type :before (:server from) :after (:server to)}]
               (t/diff-snapshots from to)))))))

(deftest lifecycle-order
  (t/start-server! *server*)
  (let [empty-server (t/snapshot *server*)
        {s :session-id w :window-id p :pane-id} (u/session! {:name "first" :window-name "main"})
        a (t/snapshot *server*)]
    (t/rename-session! *server* s "second")
    (t/rename-window! *server* w "renamed")
    (t/resize-window! *server* w {:width 91 :height 28})
    (t/set-pane-title! *server* p "new title")
    (let [b (t/snapshot *server*)]
      (t/kill-server! *server*)
      (testing "saved observations work offline and the same observation is a no-op"
        (is (= [] (t/diff-snapshots b b)))
        (is (= [[:session-created s] [:window-created w] [:link-added [s 0]] [:pane-created p]]
               (events empty-server a)))
        (is (= [[:session-removed s] [:window-removed w] [:link-removed [s 0]] [:pane-removed p]]
               (events a empty-server)))
        (is (= [[:session-renamed s] [:window-renamed w] [:window-resized w]
                [:pane-resized p] [:pane-title-changed p]]
               (events a b)))
        (is (= [] (events a (assoc-in a [:panes p :cursor-x] 100)))))
      (testing "do not interpret partial or conflicting reads as removals"
        (doseq [bad [false (dissoc a :windows) (assoc a :panes {})
                     (assoc-in a [:links [s 0] :window-id] "@404")
                     (assoc-in a [:links [s 0] :active?] false)
                     (assoc-in a [:panes p :active?] false)]]
          (is (= :babashka.tmux/inconsistent-snapshot (:type (failure a bad)))))))))

(deftest window-links-and-focus
  (let [{s :session-id w :window-id} (u/session! {:window-name "one"})
        {other :window-id} (t/new-window! *server* {:target s :name "two" :cmd ["cat"]})
        a (t/snapshot *server*)]
    (t/link-window! *server* w (str s ":3"))
    (let [b (t/snapshot *server*)
          focus (first (t/diff-snapshots a b))]
      (is (= [[:session-focus-changed s] [:link-added [s 3]]] (events a b)))
      (is (= [{:index 0 :window-id w} {:index 3 :window-id w}]
             (mapv #(get-in focus [% :active-link]) [:before :after])))
      (is (= :multiple-active (:reason (failure a (assoc-in b [:links [s 0] :active?] true)))))
      (t/link-window! *server* other (str s ":3") {:kill? true})
      (let [c (t/snapshot *server*)]
        (is (= [[:session-focus-changed s] [:link-replaced [s 3]]] (events b c)))
        (t/move-window! *server* (str s ":3") (str s ":7"))
        (is (= [[:session-focus-changed s] [:link-removed [s 3]] [:link-added [s 7]]]
               (events c (t/snapshot *server*))))))))

(deftest pane-lifetime
  (let [{s :session-id p :pane-id w :window-id} (u/session! {:window-name "one"})
        {q :pane-id} (t/split-window! *server* p {:cmd ["cat"]})
        {dst :window-id} (t/new-window! *server* {:target s :name "two" :cmd ["cat"]})
        a (t/snapshot *server*)]
    (t/select-pane! *server* q)
    (let [b (t/snapshot *server*)]
      (is (= [[:window-focus-changed w]] (events a b)))
      (is (= q (get-in (first (t/diff-snapshots a b)) [:after :active-pane-id])))
      (t/move-pane! *server* q dst)
      (let [moved (t/snapshot *server*)
            for-pane (fn [x y] (mapv :type (filter #(= q (:id %)) (t/diff-snapshots x y))))]
        (is (= dst (get-in moved [:panes q :window-id])))
        (is (= [:pane-moved] (for-pane b moved)))
        (t/set-option! *server* "remain-on-exit" "on" {:scope :pane :target q})
        (t/respawn-pane! *server* q {:kill? true :cmd ["sh" "-c" "exit 3"]})
        (is (u/eventually #(:dead? (t/pane *server* q))))
        (let [dead (t/snapshot *server*)]
          (is (= [:pane-died] (for-pane moved dead)))
          (is (= 3 (get-in dead [:panes q :dead-status])))
          (t/respawn-pane! *server* q {:cmd ["cat"]})
          (let [live (t/snapshot *server*)]
            (is (= [:pane-respawned] (for-pane dead live)))
            (is (= [:pane-respawned] (for-pane moved live)) "PID changed between two live samples")
            (t/kill-pane! *server* q)
            (is (= [:pane-removed] (for-pane live (t/snapshot *server*))))))))))

(deftest independent-client-views
  (let [{a :session-id} (u/session! {:window-name "one"})
        {b :session-id} (u/session! {:window-name "two"})
        initial (t/snapshot *server*)]
    (c/with-connection [first-client *server* {:session a}]
      (let [srv (c/server first-client)
            one (t/snapshot srv)
            id (first (keys (:clients one)))]
        (is (= [[:client-attached id]] (events initial one)))
        (is (= [[:client-resized id]] (events one (update-in one [:clients id :width] inc))))
        (is (= :missing-pane (:reason (failure one (assoc-in one [:attachments id :pane-id] "%404")))))
        (is (= :invalid-attachments (:reason (failure one (assoc one :attachments {})))))
        (c/with-connection [second-client *server* {:session b}]
          (let [both (t/snapshot srv)
                other (first (remove #{id} (keys (:clients both))))]
            (is (= [[:client-attached other]] (events one both)))
            (t/switch-client! srv b)
            (t/switch-client! (c/server second-client) a)
            (let [swapped (t/snapshot *server*)
                  delta (t/diff-snapshots both swapped)]
              (is (= (mapv #(vector :client-attachment-changed %) (sort [id other]))
                     (events both swapped)))
              (is (= {id [a b] other [b a]}
                     (into {} (map (fn [{:keys [id before after]}]
                                     [id (mapv (comp :session-id :attachment) [before after])])
                                   delta))))
              (c/close! second-client)
              (is (= [[:client-detached other]] (events swapped (t/snapshot srv))))
              (is (= :babashka.tmux.control/closed
                     (try (t/snapshot (c/server second-client))
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))))))
