(ns babashka.tmux.message-test
  (:require [babashka.tmux :as t]
            [babashka.tmux.control :as c]
            [babashka.tmux.test-util :as u]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- messages [conn]
  (let [events (atom [])]
    (c/add-listener! conn :messages
                     #(when (= :message (:type %)) (swap! events conj (:text %))))
    events))

(deftest targeted-control-messages
  (t/with-temp-server [srv]
    (let [{a :session-id} (t/new-session! srv {:name "alpha" :cmd ["cat"]})
          {b :session-id p :pane-id} (t/new-session! srv {:name "beta" :cmd ["cat"]})]
      (c/with-connection [sender srv {:session a}]
        (c/with-connection [receiver srv {:session b}]
          (let [client (:name (first (t/list-clients srv {:target b})))
                sent (messages sender)
                received (messages receiver)
                literal "  -hello #{session_name} %Y : 雪  "
                expected (str client " beta " p)]
            (doseq [server [srv (c/server sender) (c/server receiver)]]
              (is (nil? (t/display-message! server client literal)))
              (is (nil? (t/display-message! server client
                                          (t/fmt "#{client_name} #{session_name} #{pane_id}"))))
              (is (= p (t/query server p "#{pane_id}"))))
            (t/display-message! srv client ";")
            (t/display-message! srv client "")
            (is (u/eventually #(= [literal expected literal expected literal expected ";" ""] @received)))
            (is (empty? @sent))
            (is (= ::t/invalid-target
                   (:type (failure #(t/display-message! srv client "terminal only" {:delay-ms 20})))))
            (c/close! receiver)
            (is (= ::t/client-not-found
                   (:type (failure #(t/display-message! (c/server sender) client "gone")))))))))))

(deftest message-validation
  (t/with-temp-server [srv]
    (let [{s :session-id} (t/new-session! srv {:cmd ["cat"]})]
      (c/with-connection [conn srv {:session s :read-only? true}]
        (let [client (:name (first (t/list-clients srv)))]
          (is (= ::t/read-only-client
                 (:type (failure #(t/display-message! (c/server conn) client "read-only")))))
          (is (= ::t/invalid-target (:type (failure #(t/display-message! srv nil "bad")))))
          (doseq [message [nil {} "a\u0000b" (t/fmt "a\u0000b")]]
            (is (= ::t/invalid-argument (:type (failure #(t/display-message! srv client message))))))
          (doseq [ms [-1 0.5 "500" 2147483648]]
            (is (= ::t/invalid-argument
                   (:type (failure #(t/display-message! srv client "bad" {:delay-ms ms}))))))
          (with-redefs [t/list-commands (constantly [{:name "display-message" :usage "[-c client] [-t pane]"}])]
            (is (= [::t/unsupported "-l"]
                   ((juxt :type :flag) (failure #(t/display-message! srv client "#{session_name}")))))))))))

(deftest detached-history
  (t/with-temp-server [srv]
    (t/new-session! srv {:cmd ["cat"]})
    (let [version (:version (t/server-info srv))]
      (cond
        (= version "3.5a")
        (is (str/includes? (:err (failure #(t/show-messages srv))) "no current client"))

        (#{"3.7c" "3.8"} version)
        (is (some #(str/includes? % "command: show-messages") (t/show-messages srv)))))))

(defn- attach-terminal! [outer srv session]
  ;; The outer pane is a real pseudo-terminal, independent of the test
  ;; runner's stdin. Explicitly target the inner server's private socket.
  (:pane-id (t/new-session! outer
                            {:cmd ["env" "TMUX=" "TMUX_PANE=" "TERM=xterm-256color"
                                   "tmux" "-u" "-S" (:socket-path srv) "-f" "/dev/null"
                                   "attach-session" "-t" session]})))

(deftest terminal-status-and-history
  (t/with-temp-server [srv]
    (t/with-temp-server [outer]
      (let [{a :session-id} (t/new-session! srv {:name "alpha" :cmd ["cat"]})
            {b :session-id} (t/new-session! srv {:name "beta" :cmd ["cat"]})
            pane (attach-terminal! outer srv b)
            client (u/eventually #(some :tty (t/list-clients srv {:target b})))
            literal "-status #{session_name} %Y 雪;"
            expanded "session beta"]
        (is (string? client))
        (is (u/screen-contains? outer pane "[beta]"))
        (c/with-connection [sender srv {:session a}]
          (let [server (c/server sender)]
            (t/display-message! srv client literal {:delay-ms 0})
            (is (u/screen-contains? outer pane literal))
            (t/display-message! server client (t/fmt "session #{session_name}")
                                {:delay-ms 5000 :ignore-keys? true})
            (is (u/screen-contains? outer pane expanded))
            (testing "the log includes terminal messages from another session, newest first"
              (doseq [via [srv server]]
                (let [lines (t/show-messages via)
                      statuses (filter #(str/includes? % (str client " message: ")) lines)]
                  (is (vector? lines))
                  (is (= [expanded literal]
                         (mapv #(last (str/split % #" message: " 2)) (take 2 statuses)))))))
            (testing "only request -C where advertised"
              (let [display #(t/display-message! server client "continue" {:no-freeze? true})]
                (if (t/supports-flag? server "display-message" "-C")
                  (is (nil? (display)))
                  (is (= [::t/unsupported "-C"] ((juxt :type :flag) (failure display)))))))
            (t/set-option! srv "message-limit" 0 {:scope :server})
            (is (= [] (t/show-messages server)))))))))
