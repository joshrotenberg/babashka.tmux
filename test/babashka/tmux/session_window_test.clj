(ns babashka.tmux.session-window-test
  (:require [babashka.fs :as fs]
            [babashka.tmux :as t]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(deftest sessions-test
  (let [dir (str (fs/canonicalize (fs/temp-dir)))
        {:keys [session-id window-id pane-id]}
        (u/session! {:name "one" :window-name "main" :cwd dir :width 120 :height 40})]
    (is (re-matches #"\$\d+" session-id))
    (is (re-matches #"@\d+" window-id))
    (is (re-matches #"%\d+" pane-id))
    (is (t/has-session? *server* (t/exact "one")))
    (is (false? (t/has-session? *server* (t/exact "on"))) "exact does not match a prefix")
    (let [[s] (t/list-sessions *server*)]
      (is (= {:id session-id :name "one" :windows 1 :attached 0}
             (select-keys s [:id :name :windows :attached])))
      (is (= dir (str (fs/canonicalize (:path s))))))
    (let [[w] (t/list-windows *server* {:target session-id})]
      (is (= ["main" 120 40] ((juxt :name :width :height) w))))
    (testing "rename"
      (t/rename-session! *server* session-id "two")
      (is (= ["two"] (map :name (t/list-sessions *server*)))))
    (testing ":fields, :extra and :filter"
      (u/session! {:name "three"})
      (is (= [{:name "two" :mine "x"}]
             (t/list-sessions *server* {:fields [:name]
                                        :extra {:mine "x"}
                                        :filter "#{==:#{session_name},two}"}))))
    (testing "kill"
      (t/kill-session! *server* (t/exact "three"))
      (is (= ["two"] (map :name (t/list-sessions *server*)))))))

(deftest session-env-test
  (let [{:keys [pane-id]} (t/new-session! *server* {:shell "echo \"[$BBT_A]\"; cat"
                                                    :env {"BBT_A" "hello"}})]
    (is (u/screen-contains? *server* pane-id "[hello]"))))

(deftest group-test
  (let [{:keys [session-id]} (u/session! {:name "a"})]
    (t/new-session! *server* {:name "b" :group session-id})
    (is (= 2 (count (remove nil? (map :group (t/list-sessions *server*))))))))

(deftest windows-test
  (let [{:keys [session-id window-id]} (u/session! {:name "s" :window-name "cat"})
        w2 (t/new-window! *server* {:target session-id :name "two" :cmd ["cat"]})
        w3 (t/new-window! *server* {:target session-id :name "three" :cmd ["cat"]})
        names #(mapv :name (t/list-windows *server* {:target session-id}))]
    (is (= ["cat" "two" "three"] (names)))
    (is (= window-id (:id (first (filter :active? (t/list-windows *server* {:target session-id})))))
        "new windows do not take focus by default")
    (t/select-window! *server* (:window-id w2))
    (is (= "two" (:name (first (filter :active? (t/list-windows *server* {:target session-id}))))))
    (t/rename-window! *server* (:window-id w3) "drei")
    (is (= ["cat" "two" "drei"] (names)))
    (t/swap-window! *server* (:window-id w2) (:window-id w3))
    (is (= ["cat" "drei" "two"] (names)))
    (t/kill-window! *server* window-id)
    (t/renumber-windows! *server* session-id)
    (is (= [0 1] (map :index (t/list-windows *server* {:target session-id}))))
    (testing "move to another session"
      (let [{other :session-id} (u/session! {:name "o"})]
        (t/move-window! *server* (:window-id w2) (str other ":"))
        (is (= ["drei"] (names)))
        (is (some #{"two"} (map :name (t/list-windows *server* {:target other}))))))
    (testing "link and unlink"
      (let [{other :session-id} (u/session! {:name "l"})]
        (t/link-window! *server* (:window-id w3) (str other ":"))
        (is (some #{"drei"} (map :name (t/list-windows *server* {:target other}))))
        (t/unlink-window! *server* (str other ":drei"))
        (is (not-any? #{"drei"} (map :name (t/list-windows *server* {:target other}))))))
    (testing "list all"
      (is (<= 3 (count (t/list-windows *server* {:all? true})))))))

(deftest respawn-window-test
  (let [{:keys [window-id pane-id]} (u/session!)]
    (t/respawn-window! *server* window-id {:kill? true :shell "echo respawned; cat"})
    (is (u/screen-contains? *server* pane-id "respawned"))))

(deftest resize-window-test
  (let [{:keys [window-id]} (u/session!)]
    (t/resize-window! *server* window-id {:width 100 :height 30})
    (is (= [100 30] ((juxt :width :height) (first (t/list-windows *server* {:all? true})))))
    (t/resize-window! *server* window-id {:left 10})
    (is (= 90 (:width (first (t/list-windows *server* {:all? true})))))))

(deftest layout-test
  (let [{:keys [window-id pane-id]} (u/session!)]
    (t/split-window! *server* pane-id {:cmd ["cat"]})
    (t/split-window! *server* pane-id {:cmd ["cat"]})
    (t/select-layout! *server* window-id :even-horizontal)
    (let [panes (t/list-panes *server* {:target window-id})]
      (is (apply = (map :height panes)))
      (is (= 1 (count (set (map :top panes))))))
    (let [layout (:layout (first (t/list-windows *server* {:all? true})))]
      (t/select-layout! *server* window-id :even-vertical)
      (is (not= layout (:layout (first (t/list-windows *server* {:all? true})))))
      (t/select-layout! *server* window-id layout)
      (is (= layout (:layout (first (t/list-windows *server* {:all? true}))))))
    (t/next-layout! *server* window-id)
    (let [before (map :id (t/list-panes *server* {:target window-id}))]
      (t/rotate-window! *server* window-id)
      (is (not= before (map :id (t/list-panes *server* {:target window-id})))))))
