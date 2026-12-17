(ns clj-tmux.server-test
  (:require [babashka.fs :as fs]
            [clj-tmux.control :as c]
            [clj-tmux.core :as t]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(deftest no-server-test
  (is (false? (t/server-running? *server*)))
  (is (= [] (t/list-sessions *server*)))
  (is (= [] (t/list-panes *server* {:all? true})))
  (is (false? (t/has-session? *server* "x")))
  (is (false? (t/kill-server! *server*)))
  (let [e (try (t/capture-pane *server* "%0") nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (t/no-server? e))
    (is (= :babashka.tmux/no-server (:type (ex-data e))))
    (is (= 1 (:exit (ex-data e))))
    (is (vector? (:cmd (ex-data e))))))

(deftest session-lookup-failure-test
  ;; tmux exits 1 for both a missing session and a failed connection.
  ;; A non-directory component reliably produces ENOTDIR, even as root.
  (let [error (try (t/has-session? {:socket-path "/dev/null/socket"} "=work")
                   nil
                   (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (is (= :babashka.tmux/error (:type error)))
    (is (= 1 (:exit error)))
    (is (seq (:err error)))))

(deftest start-and-kill-test
  (t/start-server! *server*)
  (is (t/server-running? *server*) "exit-empty is off, so an empty server stays up")
  (u/session!)
  (let [{:keys [pid version socket-path start-time]} (t/server-info *server*)]
    (is (pos-int? pid))
    (is (string? version))
    (is (pos-int? start-time))
    (is (fs/exists? socket-path))
    (is (true? (t/kill-server! *server*)))
    (is (false? (t/server-running? *server*)))
    (testing "the socket file is removed"
      (is (not (fs/exists? socket-path))))))

(deftest socket-path-test
  ;; The default temp dir on macOS is too long for a socket path.
  (let [dir (fs/create-temp-dir {:dir "/tmp" :prefix "bbt"})
        server {:socket-path (str (fs/path dir "s"))}]
    (try
      (t/new-session! server {:cmd ["cat"]})
      (is (= (str (fs/canonicalize (:socket-path server)))
             (str (fs/canonicalize (:socket-path (t/server-info server))))))
      (finally
        (t/kill-server! server)
        (fs/delete-tree dir))))
  (testing "a socket path that is too long fails before running tmux"
    (let [e (try (t/list-sessions {:socket-path (apply str "/tmp/" (repeat 120 "a"))}) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= :babashka.tmux/socket-path-too-long (:type (ex-data e)))))))

(deftest config-test
  (testing "servers on a socket start with an empty config"
    (u/session!)
    (is (= "" (t/query *server* "%0" "#{@bbtmux_conf}"))))
  (testing ":config loads a file"
    (let [conf (fs/create-temp-file {:suffix ".conf"})
          server (u/new-server)]
      (spit (str conf) "set -g @bbtmux_conf loaded\n")
      (try
        (t/new-session! (assoc server :config (str conf)) {:cmd ["cat"]})
        (is (= "loaded" (t/show-option server "@bbtmux_conf" {:scope :global})))
        (finally
          (t/kill-server! server)
          (fs/delete conf))))))

(deftest pane-identity-test
  (let [{:keys [pane-id]} (u/session!)
        id (t/pane-identity *server* pane-id)]
    (is (= pane-id (:pane-id id)))
    (is (t/same-pane? *server* id))
    (testing "a restarted server reuses the pane id, but not the identity"
      (t/kill-server! *server*)
      (Thread/sleep 1100)
      (is (= pane-id (:pane-id (u/session!))))
      (is (false? (t/same-pane? *server* id))))))

(deftest pane-process-identity-test
  (let [{:keys [session-id pane-id]} (u/session!)]
    (t/set-option! *server* "remain-on-exit" "on" {:scope :pane :target pane-id})
    (c/with-connection [conn *server* {:session session-id}]
      (doseq [server [*server* (c/server conn)]]
        (let [id (t/pane-identity server pane-id)]
          (is (= (:pid (t/pane server pane-id)) (:pane-pid id)))
          (testing "a respawned pane keeps its id, but not the identity"
            (t/respawn-pane! server pane-id {:kill? true :cmd ["cat"]})
            (is (= pane-id (:pane-id (t/pane-identity server pane-id))))
            (is (false? (t/same-pane? server id)))))
        (let [id (t/pane-identity server pane-id)]
          (testing "a retained pane loses the identity when its process exits"
            (is (true? (t/same-pane? server id)))
            (t/send-keys! server pane-id "C-d")
            (is (u/eventually #(not (t/same-pane? server id))))
            (is (nil? (:pane-pid (t/pane-identity server pane-id)))))
          (t/respawn-pane! server pane-id {:cmd ["cat"]}))))))

(deftest raw-test
  (u/session!)
  (is (= "x\ny;\n" (t/tmux! *server* "display-message" "-p" "x" ";" "display-message" "-p" "y;")))
  (t/tmux! *server* {:in "from stdin"} "load-buffer" "-b" "raw" "-")
  (is (= "from stdin" (t/show-buffer *server* {:name "raw"}))))

(deftest clients-test
  (u/session!)
  (is (= [] (t/list-clients *server*))))
