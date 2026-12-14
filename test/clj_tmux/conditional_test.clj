(ns clj-tmux.conditional-test
  (:require [babashka.fs :as fs]
            [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- show [text] ["display-message" "-p" "-l" "--" text])

(deftest format-branches
  (t/with-temp-server [srv]
    (let [{s :session-id p :pane-id} (t/new-session! srv {:cmd ["cat"]})
          {q :pane-id} (t/split-window! srv p {:cmd ["cat"]})
          query ["display-message" "-p" "#{pane_id}"]
          write ["set-buffer" "-b" "check" "bad"]
          payload "  '\"; set-buffer -b check bad; $HOME \\ #{pane_id} %1 %% 雪 {};"]
      (t/set-buffer! srv "before" {:name "check"})
      (c/with-connection [conn srv {:session s}]
        (doseq [server [srv (c/server conn)]]
          (testing "both branches default to the inactive target pane"
            (is (= (str q "\n")
                   (t/if-format! server q (t/fmt (str "#{==:#{pane_id}," q "}")) query write)))
            (is (= (str q "\n") (t/if-format! server q (t/fmt "#{pane_active}") write query)))
            (is (= (str p "\n") (t/if-format! server q (t/fmt "1")
                                              ["display-message" "-p" "-t" p "#{pane_id}"]))))
          (testing "format truth and no implicit shell evaluation"
            (is (= "" (t/if-format! server q (t/fmt "") write)))
            (is (= "" (t/if-format! server q (t/fmt "0abc") write)))
            (is (= ";\n" (t/if-format! server q (t/fmt "false") (show ";") write)))
            (is (= (str payload "\n") (t/if-format! server q (t/fmt "0") write (show payload)))))
          (testing "only the selected branch runs, including failures"
            (is (= :babashka.tmux/error (:type (failure #(t/if-format! server p (t/fmt "1")
                                                            ["kill-pane" "-t" "%99999"])))))
            (is (= :babashka.tmux/pane-not-found
                   (:type (failure #(t/if-format! server "%99999" (t/fmt "0") write write)))))
            (is (= "before" (t/show-buffer server {:name "check"})))
            (is (= p (t/query server p "#{pane_id}")))))
        (testing "a stale pane ID cannot redirect a branch to the active pane"
          (t/kill-pane! srv q)
          (is (= :babashka.tmux/pane-not-found
                 (:type (failure #(t/if-format! (c/server conn) q (t/fmt "1") write write)))))
          (is (= "before" (t/show-buffer srv {:name "check"})))))
      (c/with-connection [conn srv {:session s :read-only? true}]
        (is (= :babashka.tmux/read-only-client
               (:type (failure #(t/if-format! (c/server conn) p (t/fmt "1") write)))))))))

(deftest shell-branches
  (t/with-temp-server [srv]
    (let [{s :session-id p :pane-id} (t/new-session! srv {:cmd ["cat"]})
          {q :pane-id} (t/split-window! srv p {:cmd ["cat"]})
          query ["display-message" "-p" "#{pane_id}"]
          root (fs/create-temp-dir)
          dir (fs/path root "test's #{pane_id} #[style]")
          payload "'\" ; $HOME $(echo bad) #{pane_id} ##[x] %1 %% \\ 雪"]
      (try
        (fs/create-dirs dir)
        (c/with-connection [conn srv {:session s}]
          (doseq [server [srv (c/server conn)]]
            (testing "only the exit status selects a branch, with the inactive pane as default"
              (is (= (str q "\n") (t/if-shell! server q {:shell "printf ignored\nexit 0"}
                                               query (show "wrong"))))
              (is (= (str q "\n") (t/if-shell! server q {:shell "echo ignored >&2; exit 7"}
                                               (show "wrong") query)))
              (is (= "" (t/if-shell! server q {:shell "false"} (show "wrong"))))
              (is (= (str p "\n") (t/if-shell! server q {:shell "true"}
                                               ["display-message" "-p" "-t" p "#{pane_id}"]))))
            (testing "literal argv, directory and selected command arguments"
              (let [path (fs/path dir "proof")
                    value (str payload "\nsecond\rline")
                    opts {:cwd (str dir) :cmd ["sh" "-c" "printf %s \"$1\" >proof" "sh" value]}]
                (is (= (str payload "\n") (t/if-shell! server q opts (show payload))))
                (is (= value (slurp (str path))))
                (fs/delete path)
                (is (= "missing\n" (t/if-shell! server q (assoc opts :cwd (str path))
                                                 (show "wrong") (show "missing"))))
                (is (= :babashka.tmux/pane-not-found
                       (:type (failure #(t/if-shell! server "%99999" opts (show "wrong"))))))
                (is (not (fs/exists? path)))))
            (testing "selected command failures propagate"
              (is (= :babashka.tmux/error (:type (failure #(t/if-shell! server p {:shell "false"}
                                                              (show "ok") ["kill-pane" "-t" "%99999"])))))
              (is (= p (t/query server p "#{pane_id}")))))
          (testing "a job cannot redirect its branch when its pane disappears"
            (doseq [status [0 7]]
              (let [{id :pane-id} (t/split-window! srv p {:cmd ["cat"]})
                    server (c/server conn)
                    channel (str "release-" status)
                    opts {:cmd ["sh" "-c" "touch \"$2\"; tmux -S \"$1\" wait-for \"$2\"; exit \"$3\""
                                "sh" (:socket-path srv) channel (str status)]
                          :cwd (str root) :timeout-ms 8000}
                    write ["set-buffer" "-b" "check" "bad"]
                    job (future (failure #(t/if-shell! server id opts write write)))]
                (is (u/eventually #(fs/exists? (fs/path root channel))))
                (is (not (realized? job)))
                (is (= p (t/query server p "#{pane_id}")))
                (t/set-buffer! srv "before" {:name "check"})
                (t/kill-pane! srv id)
                (t/wait-for! srv channel {:signal? true})
                (is (= :babashka.tmux/pane-not-found (:type (deref job 5000 :timeout))))
                (is (= "before" (t/show-buffer srv {:name "check"}))))))
          (is (= :babashka.tmux/timeout
                 (:type (failure #(t/if-shell! srv p {:cmd ["sleep" "1"] :timeout-ms 25}
                                               (show "done")))))))
        (c/with-connection [observer srv {:session s :read-only? true}]
          (is (= :babashka.tmux/read-only-client
                 (:type (failure #(t/if-shell! (c/server observer) p {:shell "true"} query))))))
        (finally (fs/delete-tree root))))))

(deftest shell-condition-validation
  (let [ok (show "ok")]
    (doseq [opts [nil "true" (t/fmt "1") {} {:shell (t/fmt "true")} {:cmd ["true"] :shell "true"}
                  {:cmd []} {:cmd ["echo" "\u0000"]} {:shell "true" :cwd "relative"}
                  {:shell "true" :include-stderr? true} {:shell "true" :background? true}]]
      (is (= :babashka.tmux/invalid-argument (:type (failure #(t/if-shell! {} "%0" opts ok))))))
    (is (= :babashka.tmux/invalid-target (:type (failure #(t/if-shell! {} "@1" {:shell "true"} ok)))))
    (is (= :babashka.tmux/invalid-argument (:type (failure #(t/if-shell! {} "%0" {:shell "true"} ok [])))))
    (with-redefs [t/list-commands (constantly [])]
      (is (= :babashka.tmux/unsupported (:type (failure #(t/if-shell! {} "%0" {:shell "true"} ok))))))))

(deftest conditional-control-replies
  (t/with-temp-server [srv]
    (let [{s :session-id p :pane-id} (t/new-session! srv {:cmd ["cat"]})]
      (c/with-connection [conn srv {:session s}]
        (let [server (c/server conn)
              calls (mapv (fn [n]
                            (future
                              (let [branch (c/command-line (show (str n)))]
                                (case (mod n 4)
                                  0 (c/command! conn ["if" "-F" "1" branch])
                                  1 (t/tmux! server "if-shell" "-F" "1" branch)
                                  2 (t/if-format! server p (t/fmt "1") (show (str n)))
                                  3 (c/command! conn (show (str n)))))))
                          (range 16))]
          (is (= (mapv #(str % "\n") (range 16)) (mapv deref calls)))
          (is (= :babashka.tmux/error (:type (failure #(c/command! conn ["if" "-F" "1" "unknown-command"])))))
          (is (= p (t/query server p "#{pane_id}"))))))))

(deftest conditional-validation
  (let [ok (show "ok")]
    (doseq [branch [nil [] [1] [""] "kill-pane" ["display-message" "a\nb"] ["x\u0000"]]]
      (is (= :babashka.tmux/invalid-argument (:type (failure #(t/if-format! {} "%0" (t/fmt "1") branch))))))
    (doseq [condition [nil "1" (t/fmt "x\ny") (t/fmt "x\u0000")]]
      (is (= :babashka.tmux/invalid-argument (:type (failure #(t/if-format! {} "%0" condition ok))))))
    (is (= :babashka.tmux/invalid-argument (:type (failure #(t/if-format! {} "%0" (t/fmt "1") ok [])))))
    (doseq [target [nil "" "%01" "$0:@0.%999" "#{pane_id}"]]
      (is (= :babashka.tmux/invalid-target (:type (failure #(t/if-format! {} target (t/fmt "1") ok))))))
    (with-redefs [t/list-commands (constantly [{:name "if-shell" :usage "[-t target-pane]"}])]
      (is (= :babashka.tmux/unsupported (:type (failure #(t/if-format! {} "%0" (t/fmt "1") ok))))))))
