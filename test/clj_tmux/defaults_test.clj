(ns clj-tmux.defaults-test
  "Calls without an options map, scopes and rejected arguments."
  (:require [babashka.fs :as fs]
            [clj-tmux.control :as c]
            [clj-tmux.core :as t]
            [clj-tmux.io :as tio]
            [clj-tmux.lifecycle :as life]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest layout-defaults-test
  (let [{:keys [session-id window-id pane-id]} (t/new-session! *server*)
        split (:pane-id (t/split-window! *server* pane-id))
        window (t/new-window! *server*)]
    (is (= 1 (count (t/list-sessions *server*))))
    (is (= #{window-id (:window-id window)} (set (map :id (t/list-windows *server*)))))
    (is (seq (t/list-panes *server*)))
    (testing "a pane moves to its own window and back"
      (let [broken (:window-id (t/break-pane! *server* split))]
        (is (= broken (:window-id (t/pane *server* split))))
        (t/join-pane! *server* split pane-id)
        (is (= window-id (:window-id (t/pane *server* split))))))
    (testing "refresh-client! picks the only client"
      (c/with-connection [_ *server* {:session session-id}]
        (is (nil? (t/refresh-client! *server*)))))))

(deftest respawn-defaults-test
  (let [{:keys [window-id pane-id]} (u/session!)
        exited? #(:dead? (t/pane *server* pane-id))]
    (t/set-option! *server* "remain-on-exit" "on" {:scope :window :target window-id})
    (doseq [[respawn! target] [[t/respawn-pane! pane-id] [t/respawn-window! window-id]]]
      (is (some? (failure #(respawn! *server* target))) "a running command is left alone")
      (t/send-keys! *server* pane-id "C-d")
      (is (u/eventually exited?))
      (respawn! *server* target)
      (is (not (exited?)))
      (is (= "cat" (u/eventually #(#{"cat"} (:current-command (t/pane *server* pane-id)))))
          "the original command runs again"))))

(deftest buffer-defaults-test
  (let [{:keys [pane-id]} (u/session!)
        path (str (fs/create-temp-file))]
    (try
      (t/set-buffer! *server* "from-set")
      (is (= "from-set" (t/show-buffer *server*)))
      (t/load-buffer! *server* "from-load")
      (is (= "from-load" (t/show-buffer *server*)) "the latest buffer is the default")
      (t/save-buffer! *server* path)
      (is (= "from-load" (slurp path)))
      (t/paste-buffer! *server* pane-id)
      (is (u/screen-contains? *server* pane-id "from-load"))
      (t/delete-buffer! *server*)
      (is (= "from-set" (t/show-buffer *server*)))
      (finally (fs/delete path)))))

(deftest session-scope-defaults-test
  (u/session!)
  (testing "options"
    (t/set-option! *server* "@default" "1")
    (is (= "1" (t/show-option *server* "@default")))
    (is (= "1" (get (t/show-options *server*) "@default")))
    (t/unset-option! *server* "@default")
    (is (nil? (t/show-option *server* "@default"))))
  (testing "environment"
    (t/set-environment! *server* "BBTMUX_DEFAULT" "1")
    (is (= "1" (get (t/show-environment *server*) "BBTMUX_DEFAULT")))
    (t/unset-environment! *server* "BBTMUX_DEFAULT")
    (is (not (contains? (t/show-environment *server*) "BBTMUX_DEFAULT"))))
  (testing "hooks"
    (t/set-hook! *server* "session-renamed" "set-option -g @ran yes")
    (is (= ["session-renamed[0]"] (keys (t/show-hooks *server*))))
    (t/run-hook! *server* "session-renamed")
    (is (= "yes" (t/show-option *server* "@ran" {:scope :global})))
    (t/unset-hook! *server* "session-renamed")
    (is (empty? (t/show-hooks *server*))))
  (testing "key bindings use the prefix table"
    (let [bound? (fn [] (some #(str/includes? % "bbtmux-default") (t/list-keys *server*)))]
      (t/bind-key! *server* "F5" ["display-message" "bbtmux-default"])
      (is (bound?))
      (t/unbind-key! *server* "F5")
      (is (not (bound?))))))

(deftest scopes-test
  (let [{:keys [session-id window-id pane-id]} (u/session!)]
    (testing "a global window option applies to windows without their own value"
      (t/set-option! *server* "@scoped" "global" {:scope :global-window})
      (is (= "global" (t/show-option *server* "@scoped" {:scope :global-window})))
      (is (= "global" (t/query *server* pane-id "#{@scoped}")))
      (t/set-option! *server* "@scoped" "window" {:scope :window :target window-id})
      (is (= "window" (t/query *server* pane-id "#{@scoped}"))))
    (testing "hooks are stored, listed and removed in each scope"
      (doseq [[hook opts] [["session-created" {:scope :global}]
                           ["session-renamed" {:scope :session :target session-id}]
                           ["window-renamed" {:scope :window :target window-id}]
                           ["window-resized" {:scope :global-window}]
                           ["pane-died" {:scope :pane :target pane-id}]]
              :let [listed #(get (t/show-hooks *server* opts) (str hook "[0]"))]]
        (testing (:scope opts)
          (is (nil? (listed)))
          (t/set-hook! *server* hook "display-message scoped" opts)
          (is (= "display-message scoped" (listed)))
          (t/unset-hook! *server* hook opts)
          (is (nil? (listed))))))))

(deftest invalid-arguments-test
  ;; Every case is rejected before a tmux command runs.
  (doseq [[label f]
          {"format" #(t/fmt 1)
           "flag" #(t/supports-flag? *server* "list-panes" "M")
           "pane direction" #(t/select-pane! *server* "%0" {:direction :sideways})
           "page direction" #(t/copy-mode! *server* "%0" {:page :left})
           "key command" #(t/bind-key! *server* "x" [])
           "option scope" #(t/set-option! *server* "@x" "1" {:scope :nowhere})
           "hook scope" #(t/set-hook! *server* "pane-died" "kill-pane" {:scope :server})
           "config path" #(t/source-file! *server* "-")
           "config string" #(t/source-string! *server* nil)
           "channel operation" #(t/wait-for! *server* "c" {:signal? true :lock? true})
           "both commands" #(t/new-session! *server* {:cmd ["cat"] :shell "cat"})
           "string command" #(t/new-session! *server* {:cmd "cat"})
           "both sockets" #(t/list-sessions {:socket-name "a" :socket-path "/tmp/b"})
           "unknown field" #(t/list-panes *server* {:fields [:nope]})
           "timeout" #(t/tmux! (assoc *server* :timeout-ms 0) "list-sessions")
           "control line break" #(c/command-line ["display-message" "a\nb"])
           "notification limit" #(c/connect *server* {:session "$0" :notification-limit 0})
           "matcher rule" #(tio/replay (tio/matcher {:bad 1}) [{:type :screen :text "x"}])
           "control character" #((tio/sanitize (tio/keys)) *server* "%0" "\u001b[201~")
           "interval" #(life/watch nil {:interval-ms 0})}]
    (testing label
      (is (= :babashka.tmux/invalid-argument (:type (failure f))))))
  (is (false? (t/server-running? *server*))))

(deftest lookup-errors-test
  (testing "a failed connection is not a missing object"
    (is (= :babashka.tmux/error (:type (failure #(t/pane {:socket-path "/dev/null/socket"} "%0"))))))
  (when-not (System/getenv "TMUX")
    (is (= {:type :babashka.tmux/missing-env :variable "TMUX"}
           (select-keys (failure t/locate) [:type :variable])))))

(deftest temp-server-startup-failure-test
  (is (= :babashka.tmux.impl.scope/startup-failed
         (:type (failure #(t/with-temp-server [_ {:tmux "false"}] :unreachable))))))

(deftest io-defaults-test
  (let [{:keys [pane-id]} (u/session!)
        w (tio/watch *server* pane-id {:sources [(tio/capture-source)]
                                       :handlers {:stable (tio/stable) :echo (tio/matcher {:hi "hi"})}})]
    (try
      (is (= :babashka.tmux.io/timeout
             (:type (failure #(tio/next-event w :echo (comp #{:match} :type) {:timeout-ms 50})))))
      (let [event (future (tio/next-event w :echo (comp #{:match} :type)))]
        (t/send-keys! *server* pane-id "hi" {:literal? true})
        (is (= :hi (:name (deref event 5000 nil)))))
      (is (:stable? (tio/await w :stable :stable?)))
      (is (= #{:stable :echo} (set (keys (tio/state w)))))
      (finally (tio/stop! w))))
  (testing "output events pass through the screen handlers"
    (let [event {:type :output :text "x"}]
      (doseq [h [(tio/stable) (tio/diff) (tio/strip-ansi)]]
        (is (= [event] (:emitted (tio/replay h [event])))))))
  (testing "a failed submit key leaves the outcome open"
    (let [{:keys [status ex]} (tio/send! *server* "%999" "x"
                                         (tio/submit (fn [& _] {:status :sent})))]
      (is (= :indeterminate status))
      (is (= :babashka.tmux/error (:type (ex-data ex)))))))
