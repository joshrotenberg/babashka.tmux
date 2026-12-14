(ns clj-tmux.mark-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest pane-marks
  (t/with-temp-server [srv]
    (let [{a :session-id w :window-id p :pane-id} (t/new-session! srv {:cmd ["cat"]})
          {q :pane-id} (t/split-window! srv p {:cmd ["cat"]})
          {b :session-id r :pane-id} (t/new-session! srv {:cmd ["cat"]})]
      (t/link-window! srv w (str b ":3") {:detached? true})
      (t/link-window! srv w (str b ":7") {:detached? true})
      (c/with-connection [conn srv {:session a}]
        (doseq [server [srv (c/server conn)]]
          (testing "one server-wide mark, even for multiple links to the same pane"
            (is (nil? (t/marked-pane-id server)))
            (is (nil? (t/mark-pane! server (str b ":3.1"))))
            (is (= q (t/marked-pane-id server)))
            (is (nil? (t/mark-pane! server q)))
            (is (= {:marked? true :active? false}
                   (t/pane server q {:fields [:marked? :active?]})))
            (is (= {[a "0"] q [b "3"] q [b "7"] q}
                   (into {} (map (juxt (juxt :session-id :idx) :id))
                         (t/list-panes server {:all? true :fields [:id :session-id]
                                               :extra {:idx "#{window_index}"}
                                               :filter "#{pane_marked}"}))))
            (is (true? (get-in (t/snapshot server) [:panes q :marked?])))
            (t/mark-pane! server r)
            (is (= r (t/marked-pane-id server)))
            (is (false? (:marked? (t/pane server q)))))
          (testing "a missing or zoom-hidden pane cannot silently replace a mark"
            (is (= :babashka.tmux/pane-not-found (:type (failure #(t/mark-pane! server "%9999")))))
            (t/resize-pane! server p {:zoom? true})
            (is (= {:type :babashka.tmux/mark-failed :pane-id q}
                   (failure #(t/mark-pane! server q))))
            (is (:zoomed? (t/window server w)))
            (is (= r (t/marked-pane-id server)))
            (t/resize-pane! server p {:zoom? true}))
          (is (nil? (t/clear-pane-mark! server)))
          (is (nil? (t/clear-pane-mark! server)))
          (is (nil? (t/marked-pane-id server)))
          (is (= p (t/query server a "#{pane_id}")))
          (is (= r (t/query server b "#{pane_id}"))))
        (t/mark-pane! srv q)
        (t/kill-pane! srv q)
        (is (nil? (t/marked-pane-id (c/server conn))))))))

(deftest mark-validation
  (doseq [bad [nil "" " " {}]]
    (is (= :babashka.tmux/invalid-target (:type (failure #(t/mark-pane! {} bad))))))
  (with-redefs [t/list-commands (constantly [{:name "select-pane" :usage "[-t target-pane]"}])]
    (is (= "-m" (:flag (failure #(t/mark-pane! {} "%0")))))
    (is (= "-M" (:flag (failure #(t/clear-pane-mark! {}))))))
  (with-redefs [t/list-commands (constantly [{:name "select-pane" :usage "[-mM] [-t target-pane]"}])
                t/pane (constantly {:id "%0" :mark nil})]
    (is (= :babashka.tmux/unsupported (:type (failure #(t/mark-pane! {} "%0")))))))
