(ns clj-tmux.floating-pane-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- geometry [server id]
  (t/pane server id {:fields [:left :top :width :height]}))

(deftest floating-panes
  (t/with-temp-server [srv]
    (let [{s :session-id w :window-id p :pane-id}
          (t/new-session! srv {:cmd ["cat"] :width 100 :height 40})
          original (geometry srv p)
          movable? (t/supports-flag? srv "move-pane" "-X")
          version (:version (t/server-info srv))]
      (c/with-connection [conn srv {:session s}]
        (doseq [server [srv (c/server conn)]]
          (is (false? (:floating? (t/pane server p))))
          (if-not (t/supports-command? server "new-pane")
            (is (= :clj-tmux.core/unsupported (:type (failure #(t/new-pane! server p {:cmd ["cat"]})))))
            (do
              (testing "a detached floating pane leaves the tiled layout and focus intact"
                (let [payload ";$HOME #{pane_id} 雪"
                      {id :pane-id :as ids}
                      (t/new-pane! server p
                                   {:left 6 :top "10%" :width "30%" :height 12
                                    :cwd "/" :env {"NOTE" "hi"}
                                    :cmd ["sh" "-c" "echo \"$PWD $NOTE $1\"; exec cat" "sh" payload]})]
                  (is (= {:session-id s :window-id w :pane-id id} ids))
                  (is (u/screen-contains? server id (str "/ hi " payload)))
                  (is (true? (:floating? (t/pane server id))))
                  (is (true? (get-in (t/snapshot server) [:panes id :floating?])))
                  (is (= [id] (mapv :id (filter :floating? (t/list-panes server {:target w})))))
                  (is (:active? (t/pane server p)))
                  (is (= original (geometry server p)))
                  (case version
                    "3.7c" (is (= {:left 6 :top 4 :width 30 :height 12} (geometry server id)))
                    "3.8" (is (= {:left 7 :top 5 :width 28 :height 10} (geometry server id)))
                    nil)
                  (testing "moving only one axis preserves the other and the size"
                    (let [before (geometry server id)]
                      (if movable?
                        (do
                          (is (nil? (t/move-floating-pane! server id {:left "9%"})))
                          (is (= (update before :left + 3) (geometry server id)))
                          (t/move-floating-pane! server id {:top 8 :left 10})
                          (is (= (-> before (update :left + 4) (update :top + 4))
                                 (geometry server id)))
                          (is (failure #(t/move-floating-pane! server p {:left 1}))))
                        (is (= :clj-tmux.core/unsupported
                               (:type (failure #(t/move-floating-pane! server id {:left 9}))))))))
                  (is (:active? (t/pane server p)))
                  (t/kill-pane! server id)
                  (is (nil? (t/pane server id)))
                  (is (failure #(t/new-pane! server id {:cmd ["cat"]})))))
              (testing "opt-in selection and cleanup"
                (let [{id :pane-id} (t/new-pane! server p {:select? true :shell "exec cat"})]
                  (is (:active? (t/pane server id)))
                  (t/kill-pane! server id)))))
          (is (= [p] (mapv :id (t/list-panes server {:target w}))))
          (is (:active? (t/pane server p)))
          (is (= original (geometry server p))))))))

(deftest floating-pane-validation
  (doseq [opts [{:width 0} {:height "101%"} {:top "#{pane_top}"} {:left -1}]]
    (is (= :clj-tmux.core/invalid-argument (:type (failure #(t/new-pane! {} "%0" opts))))))
  (doseq [opts [nil {} {:left nil} {:left "#(echo 1)"} {:top -2}]]
    (is (= :clj-tmux.core/invalid-argument (:type (failure #(t/move-floating-pane! {} "%0" opts))))))
  (is (= :clj-tmux.core/invalid-target (:type (failure #(t/new-pane! {} "")))))
  (is (= :clj-tmux.core/invalid-target (:type (failure #(t/move-floating-pane! {} nil {:left 0})))))
  (with-redefs [t/list-commands (constantly [{:name "new-pane" :usage "[-dPFt]"}
                                            {:name "move-pane" :usage "[-tX]"}])]
    (is (= "-x" (:flag (failure #(t/new-pane! {} "%0" {:width 10})))))
    (is (= "-Y" (:flag (failure #(t/move-floating-pane! {} "%0" {:left 0 :top 0})))))))
