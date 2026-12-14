(ns clj-tmux.popup-test
  (:require [babashka.fs :as fs]
            [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest terminal-popup
  (t/with-temp-server [srv]
    (t/with-temp-server [outer]
      (let [{a :session-id} (t/new-session! srv {:name "sender" :cmd ["cat"]})
            {b :session-id} (t/new-session! srv {:name "target" :cmd ["cat"]})
            term (u/attach-terminal! outer srv b)
            client (u/eventually #(some :name (t/list-clients srv {:target b})))
            visible? #(u/screen-contains? outer term %)
            dir (fs/create-temp-dir)
            program "cat's #{session_name}"
            payload "literal '#{pane_id}' $HOME ;"
            title "Popup ## #[bold] #{pane_id}"]
        (try
          (fs/create-sym-link (fs/path dir program) (fs/which "cat"))
          (is (visible? "[target]"))
          (c/with-connection [conn srv {:session a}]
            (doseq [server [srv (c/server conn)]]
              (testing "a single executable path remains literal and the sender stays responsive"
                (let [result (t/display-popup! server client
                                               {:cmd [(str "./" program)] :cwd (str dir)
                                                :width "80%" :height 10 :title title
                                                :close-on :exit})]
                  (is (visible? title))
                  (is (= :waiting (deref result 10 :waiting)))
                  (is (= "sender" (t/query (c/server conn) a "#{session_name}")))
                  (t/send-keys! outer term "C-d")
                  (is (= {:exit 0} (deref result 3000 :timeout)))))
              (testing "argv stays literal and the default holds the output until Escape"
                (let [result (t/display-popup! server client {:cmd ["printf" "%s" payload]})]
                  (is (visible? payload))
                  (is (= :waiting (deref result 100 :waiting)))
                  (t/send-keys! outer term "Escape")
                  (is (= {:exit 0} (deref result 3000 :timeout)))))
              (testing "trusted shell, environment and a format in the destination pane"
                (let [result (t/display-popup! server client
                                               {:shell "printf '%s' \"$POPUP_TEXT\"; exit 7"
                                                :env {:POPUP_TEXT "retained failure"}
                                                :title (t/fmt "In #{session_name}")
                                                :close-on :success})]
                  (is (visible? "In target"))
                  (is (visible? "retained failure"))
                  (is (= :waiting (deref result 100 :waiting)))
                  (t/send-keys! outer term "Escape")
                  (is (= {:exit 7} (deref result 3000 :timeout)))))
              (is (= {:exit 7} (deref (t/display-popup! server client {:shell "exit 7" :close-on :exit})
                                      3000 :timeout)))
              (is (= {:exit 0} (deref (t/display-popup! server client {:shell "exit 0" :close-on :success})
                                      3000 :timeout)))
              (testing "the client overlay can be cleared while the popup runs"
                (let [result (t/display-popup! server client {:cmd ["cat"] :title "Awaiting input"})]
                  (is (visible? "Awaiting input"))
                  (is (nil? (t/clear-overlay! server client)))
                  (is (= {:exit 129} (deref result 3000 :timeout))))))
            (testing "detach releases a pending popup and invalidates the client name"
              (let [server (c/server conn)
                    result (t/display-popup! server client {:cmd ["cat"] :title "Detach me"})]
                (is (visible? "Detach me"))
                (t/detach-client! srv {:client client})
                (is (= {:exit 129} (deref result 3000 :timeout)))
                (is (u/eventually #(empty? (t/list-clients srv {:target b}))))
                (is (= :babashka.tmux/client-not-found (:type (failure #(t/display-popup! server client)))))
                (is (= :babashka.tmux/client-not-found (:type (failure #(t/clear-overlay! server client))))))))
          (finally (fs/delete-tree dir)))))))

(deftest popup-validation
  (doseq [opts [{:cmd ["cat"] :shell "cat"} {:cmd "cat"} {:cmd []} {:cmd ["cat" nil]}
                {:shell ""} {:shell "a\u0000b"} {:close-on :never} {:width 0} {:height "101%"}
                {:env []} {:env {"x=y" "z"}} {:cwd false} {:title "line\nbreak"}]]
    (is (= :babashka.tmux/invalid-argument (:type (failure #(t/display-popup! {} "term" opts))))))
  (with-redefs [t/list-clients (constantly [{:name "c" :control-mode "1"}
                                           {:name "term" :tty "term" :pane-id "%0"}])
                t/list-commands (constantly [{:name "display-popup" :usage "[-c target-client] [-t target-pane]"}])]
    (is (= :babashka.tmux/invalid-target (:type (failure #(t/display-popup! {} "c")))))
    (is (= "-E" (:flag (failure #(t/display-popup! {} "term" {:close-on :success})))))
    (is (= "-C" (:flag (failure #(t/clear-overlay! {} "term")))))))
