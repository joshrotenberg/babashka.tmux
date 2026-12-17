(ns clj-tmux.menu-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest terminal-menu
  (t/with-temp-server [srv]
    (t/with-temp-server [outer]
      (let [{a :session-id} (t/new-session! srv {:name "sender" :cmd ["cat"]})
            {b :session-id p :pane-id} (t/new-session! srv {:name "target" :cmd ["cat"]})
            term (u/attach-terminal! outer srv b)
            client (u/eventually #(some :name (t/list-clients srv {:target b})))
            label "-Pick ## #{pane_id} #[bold] 雪"
            title "Menu #{session_name}"
            payload "## #[bold] '#{pane_id}' \"quotes\" $HOME \\ ; set-buffer -b picked bad;"
            items [{:label label :key "s" :command ["set-buffer" "-b" "picked" "--" payload]}
                   :separator
                   {:label (t/fmt "Pane #{pane_id}") :command ["set-buffer" "-b" "picked" "other"]}]
            hidden? #(not (str/includes? (t/capture-pane outer term) label))]
        (is (u/screen-contains? outer term "[target]"))
        (c/with-connection [conn srv {:session a}]
          (doseq [server [srv (c/server conn)]]
            (testing "the terminal sees literal text and trusted formats in its own context"
              (t/set-buffer! srv "before" {:name "picked"})
              (let [result (t/display-menu! server client items {:title title})]
                (is (u/screen-contains? outer term label))
                (is (u/screen-contains? outer term title))
                (is (u/screen-contains? outer term (str "Pane " p)))
                (is (= "sender" (t/query (c/server conn) a "#{session_name}")))
                (is (= "before" (t/show-buffer srv {:name "picked"})))
                (t/send-keys! outer term "s")
                (is (nil? (deref result 3000 :timeout)))
                (is (u/eventually hidden?))
                (is (u/eventually #(= payload (t/show-buffer srv {:name "picked"}))))))
            (testing "Escape dismisses the menu without invoking an item"
              (t/set-buffer! srv "before" {:name "picked"})
              (let [result (t/display-menu! server client items {:title (t/fmt "For #{session_name}")})]
                (is (u/screen-contains? outer term "For target"))
                (t/send-keys! outer term "Escape")
                (is (u/eventually hidden?))
                (is (nil? (deref result 3000 :timeout)))
                (is (= "before" (t/show-buffer srv {:name "picked"}))))))
          (testing "disconnect releases the sender and stale names fail"
            (let [server (c/server conn)
                  result (t/display-menu! server client items)]
              (is (u/screen-contains? outer term label))
              (t/detach-client! srv {:client client})
              (is (u/eventually #(empty? (t/list-clients srv {:target b}))))
              (is (nil? (deref result 3000 :timeout)))
              (is (= :clj-tmux.core/client-not-found (:type (failure #(t/display-menu! server client items)))))
              (is (= "before" (t/show-buffer srv {:name "picked"})))
              (is (= "sender" (t/query server a "#{session_name}"))))))))))

(deftest menu-validation
  (let [item {:label "Select" :command ["select-pane" "-t" "%1"]}]
    (doseq [items [nil [] [:separator] [{}] [(assoc item :key 1)] [(assoc item :label "")]
                   [(assoc item :label "bad\nlabel")] [(assoc item :command [])]
                   [(assoc item :command "select-pane")] [(assoc item :command ["bad\u0000"])]
                   [item (assoc item :command ["set-buffer" "a\nb"])]]]
      (is (= :clj-tmux.core/invalid-argument (:type (failure #(t/display-menu! {} "term" items))))))
    (with-redefs [t/list-clients (constantly [{:name "c" :control-mode "1"}
                                             {:name "term" :tty "term" :pane-id "%0"}])
                  t/list-commands (constantly [{:name "display-menu" :usage "[-t target-pane]"}])]
      (is (= :clj-tmux.core/invalid-target (:type (failure #(t/display-menu! {} "c" [item])))))
      (is (= :clj-tmux.core/unsupported (:type (failure #(t/display-menu! {} "term" [item]))))))))
