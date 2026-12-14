(ns clj-tmux.subscription-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- parse [^String line]
  (c/parse-notification (String. (.getBytes line "UTF-8") "ISO-8859-1")))

(deftest subscription-notifications
  (doseq [[target ids value] [["- - -" [nil nil nil] ""]
                              ["@12 33 -" ["@12" 33 nil] "  : \\123   "]
                              ["@12 33 %47" ["@12" 33 "%47"] "  Ångström : 窓 🚀\t;  "]]]
    (let [line (str "%subscription-changed a.b-1 $9 " target " : " value)
          event (parse line)]
      (is (= [:subscription-changed "a.b-1" "$9" value line]
             ((juxt :type :name :session-id :value :line) event)))
      (is (= ids ((juxt :window-id :window-index :pane-id) event)))))
  (testing "unrecognized payloads still reach listeners"
    (is (= {:type :subscription-changed :args ["future"] :line "%subscription-changed future"}
           (parse "%subscription-changed future")))))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest subscription-validation
  (with-redefs [t/supports-flag? (constantly false)]
    (doseq [name [nil :test "" "two words" "x::injected" "line\nbreak"]]
      (is (= :babashka.tmux.control/invalid-subscription (error-type #(c/subscribe! {} name "x"))))
      (is (= :babashka.tmux.control/invalid-subscription (error-type #(c/unsubscribe! {} name)))))
    (doseq [target [nil :pane "$0" "%1:format" "@1extra"]]
      (is (= :babashka.tmux.control/invalid-subscription (error-type #(c/subscribe! {} "x" target "fmt")))))
    (doseq [format [nil "a\nb" "a\rb" "a\u0000b"]]
      (is (= :babashka.tmux.control/invalid-subscription (error-type #(c/subscribe! {} "x" format)))))
    (is (= :babashka.tmux.control/unsupported (error-type #(c/subscribe! {} "x" "fmt"))))
    (is (= :babashka.tmux.control/unsupported (error-type #(c/unsubscribe! {} "x"))))))

(defn- record-changes! [conn]
  (let [changes (atom [])]
    (c/add-listener! conn :changes
                     #(when (= :subscription-changed (:type %))
                        (swap! changes conj (select-keys % [:name :session-id :window-id :pane-id :value]))))
    changes))

(defn- seen? [changes name session window pane value]
  (let [expected {:name name :session-id session :window-id window :pane-id pane :value value}]
    (some #{expected} @changes)))

(deftest live-subscriptions
  (t/with-temp-server [srv]
    (let [{sid :session-id wid :window-id pid :pane-id} (t/new-session! srv {:name "one" :cmd ["cat"]})
          {sid2 :session-id wid2 :window-id pid2 :pane-id} (t/new-session! srv {:name "two" :cmd ["cat"]})
          value "  café : 雪 ; 'quoted'  "]
      (c/with-connection [conn srv {:session sid}]
        (c/with-connection [other srv {:session sid}]
          (let [server (c/server conn)
                changes (record-changes! conn)
                independent (record-changes! other)
                output (atom "")]
            (c/add-listener! conn :output #(when (= pid (:pane %)) (swap! output str (:text %))))
            (c/subscribe! conn "opt" "#{@watch}")
            (c/subscribe! conn "session" "#{session_name}")
            (c/subscribe! conn "pane" pid "#{@watch}")
            (c/subscribe! conn "windows" :windows "#{window_id}")
            (c/subscribe! other "opt" wid "window : #{@watch}")
            (t/send-keys! server pid ["hello" "Enter"])
            (is (= "one" (t/query server pid "#{session_name}")))
            (is (u/eventually #(str/includes? @output "hello")))
            (is (u/eventually #(and (seen? changes "opt" sid nil nil "")
                                    (seen? changes "session" sid nil nil "one")
                                    (seen? changes "pane" sid wid pid "")
                                    (seen? changes "windows" sid wid nil wid)
                                    (seen? independent "opt" sid wid nil "window : ")) 5000))
            (testing "removal is local to one name and one client"
              (c/unsubscribe! conn "opt")
              (c/unsubscribe! conn "opt")
              (t/set-option! server "@watch" value {:target sid})
              (is (u/eventually #(and (seen? changes "pane" sid wid pid value)
                                      (seen? independent "opt" sid wid nil (str "window : " value))) 5000)))
            (testing "a replacement can change scope and follows the attachment"
              (c/subscribe! conn "pane" :panes "new : #{pane_id}")
              (t/switch-client! server sid2)
              (is (u/eventually #(and (seen? changes "pane" sid2 wid2 pid2 (str "new : " pid2))
                                      (seen? changes "session" sid2 nil nil "two")
                                      (seen? changes "windows" sid2 wid2 nil wid2)) 5000))
              (is (not (seen? changes "opt" sid nil nil value)))
              (is (= "two" (t/query server pid2 "#{session_name}"))))))))))
