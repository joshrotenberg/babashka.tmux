(ns babashka.tmux.hazards-test
  "tmux argv hazards. Each test fails without the handling it names."
  (:require [babashka.fs :as fs]
            [babashka.tmux :as t]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(deftest trailing-semicolon-test
  (let [{:keys [session-id pane-id]} (u/session!)]
    (testing "literal text"
      (t/send-keys! *server* pane-id "SELECT 1;" {:literal? true})
      (is (u/screen-contains? *server* pane-id "SELECT 1;")))
    (testing "an option value"
      (t/set-option! *server* "@v" "a;" {:scope :global})
      (is (= "a;" (t/show-option *server* "@v" {:scope :global}))))
    (testing "a value that is only ; is data, not a separator"
      (t/set-option! *server* "@v" ";" {:scope :global})
      (is (= ";" (t/show-option *server* "@v" {:scope :global}))))
    (testing "an option value ending in backslash and ;"
      (doseq [n (range 1 4)]
        (let [v (str "a" (apply str (repeat n "\\")) ";")]
          (t/set-option! *server* "@w" v {:scope :global})
          (is (= v (t/query *server* nil "#{@w}"))))))
    (testing "a window name"
      (let [{:keys [window-id]} (t/new-window! *server* {:target session-id :name "w;" :cmd ["cat"]})]
        (is (= "w;" (:name (first (filter #(= window-id (:id %)) (t/list-windows *server* {:target session-id}))))))))
    (testing "an environment value no longer breaks the command"
      (let [{p :pane-id} (t/new-window! *server* {:target session-id
                                                   :env {"BBT_E" "x;"}
                                                   :shell "echo \"[$BBT_E]\"; cat"})]
        (is (u/screen-contains? *server* p "[x;]"))))
    (testing "a command argument"
      (let [{p :pane-id} (t/new-window! *server* {:target session-id :cmd ["sh" "-c" "echo semi; cat;"]})]
        (is (u/screen-contains? *server* p "semi"))))))

(deftest hash-in-start-dir-test
  (testing "# in a start directory is not expanded as a format (#h is the hostname)"
    (let [parent (fs/create-temp-dir)
          dir (str (fs/canonicalize (fs/create-dirs (fs/path parent "a#hb"))))]
      (try
        ;; The program prints its own cwd. pane_current_path is read from the
        ;; process and can lag behind on Linux right after the pane starts.
        (let [{:keys [pane-id session-id]} (u/session! {:cwd dir :cmd ["sh" "-c" "pwd -P; exec cat"]
                                                        :width 200})]
          (is (u/screen-contains? *server* pane-id (str dir "\n")))
          (is (= dir (str (fs/canonicalize (:path (first (t/list-sessions *server*)))))))
          (is session-id))
        (finally (fs/delete-tree parent))))))

(deftest single-item-command-test
  (testing "a one-item :cmd runs that program even with spaces in its path"
    (let [parent (fs/create-temp-dir)
          dir (fs/create-dirs (fs/path parent "dir with space"))
          prog (str (fs/path dir "prog.sh"))]
      (spit prog "#!/bin/sh\necho single-item-ok\nexec cat\n")
      (fs/set-posix-file-permissions prog "rwxr-xr-x")
      (try
        (let [{:keys [pane-id]} (u/session! {:cmd [prog]})]
          (is (u/screen-contains? *server* pane-id "single-item-ok")))
        (finally (fs/delete-tree parent))))))

(deftest default-server-not-used-test
  (testing "test servers run on their own socket with an empty config"
    (u/session!)
    (is (re-find #"bbtmux-test-" (:socket-path (t/server-info *server*))))))

(deftest utf8-output-test
  (testing "non-ASCII and tabs survive format and option output without a UTF-8 locale"
    (let [{:keys [pane-id]} (u/session!)
          v "ünïcødé €\ttab"]
      (t/set-option! *server* "@u" v {:scope :global})
      (is (= v (t/show-option *server* "@u" {:scope :global})))
      (is (= v (get (t/show-options *server* {:scope :global}) "@u")))
      (is (= v (t/query *server* pane-id "#{@u}"))))))
