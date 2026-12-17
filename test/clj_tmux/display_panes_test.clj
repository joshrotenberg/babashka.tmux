(ns clj-tmux.display-panes-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest interactive-pane-selection
  (t/with-temp-server [srv]
    (t/with-temp-server [outer]
      (let [{a :session-id origin :pane-id} (t/new-session! srv {:cmd ["cat"]})
            {b :session-id p :pane-id} (t/new-session! srv {:name "picker" :cmd ["cat"]})
            {q :pane-id} (t/split-window! srv p {:horizontal? true :cmd ["cat"]})
            terminal (u/attach-terminal! outer srv b)
            client (u/eventually #(some :name (t/list-clients srv {:target b})))
            ;; The picker paints dimensions above the otherwise empty panes.
            visible? #(boolean (re-find #"\d+x\d+" (t/capture-pane outer terminal)))
            active #(t/query srv b "#{pane_id}")
            pane-mode? (t/supports-flag? srv "display-panes" "-s")]
        (is (u/screen-contains? outer terminal "[picker]"))
        (c/with-connection [conn srv {:session a}]
          (doseq [server [srv (c/server conn)]]
            (testing "the requested terminal receives the picker and chooses pane 1"
              (is (nil? (t/display-panes! server client {:duration-ms 5000})))
              (is (u/eventually visible?))
              (is (= pane-mode? (:in-mode? (t/pane server p))))
              (is (= p (active)))
              (t/send-keys! outer terminal "1")
              (is (u/eventually #(= q (active))))
              (is (u/eventually (complement visible?)))
              (is (= origin (t/query server a "#{pane_id}")))
              (t/select-pane! server p))
            (testing "Escape cancels without choosing another pane"
              (t/display-panes! server client {:duration-ms 5000})
              (is (u/eventually visible?))
              (t/send-keys! outer terminal "Escape")
              (is (u/eventually (complement visible?)))
              (is (= p (active))))
            (testing "the timer dismisses the picker"
              (t/display-panes! server client {:duration-ms 800})
              (is (u/eventually visible?))
              (is (u/eventually (complement visible?)))
              (is (= p (active)))))
          (testing "a departing terminal does not strand the control connection"
            (let [server (c/server conn)]
              (t/display-panes! server client {:duration-ms 800})
              (is (u/eventually visible?))
              (t/detach-client! srv {:client client})
              (is (u/eventually #(empty? (t/list-clients srv {:target b}))))
              (is (= :clj-tmux.core/client-not-found (:type (failure #(t/display-panes! server client)))))
              (is (u/eventually #(false? (:in-mode? (t/pane server p)))))
              (is (= p (active))))))))))

(deftest picker-validation
  (doseq [duration [0 -1 1.5 "50" 2147483648]]
    (is (= :clj-tmux.core/invalid-argument
           (:type (failure #(t/display-panes! {} "client" {:duration-ms duration}))))))
  (t/with-temp-server [srv]
    (let [{s :session-id} (t/new-session! srv {:cmd ["cat"]})]
      (c/with-connection [conn srv {:session s}]
        (let [client (:name (first (t/list-clients srv)))]
          (is (= :clj-tmux.core/invalid-target (:type (failure #(t/display-panes! (c/server conn) client)))))))
      (with-redefs [t/list-clients (constantly [{:name "term" :tty "term" :readonly? true}])]
        (is (= :clj-tmux.core/read-only-client (:type (failure #(t/display-panes! srv "term"))))))
      (with-redefs [t/list-clients (constantly [{:name "term" :tty "term"}])]
        (with-redefs [t/list-commands (constantly [{:name "display-panes" :usage "[-t target-pane]"}])]
          (is (= :clj-tmux.core/invalid-target (:type (failure #(t/display-panes! srv "term"))))))
        (doseq [usage ["[-t target]" "[-t target-client]" "[-b] [-t target-client]"]]
          (with-redefs [t/list-commands (constantly [{:name "display-panes" :usage usage}])]
            (is (= :clj-tmux.core/unsupported
                   (:type (failure #(t/display-panes! srv "term" {:duration-ms 1000})))))))))))
