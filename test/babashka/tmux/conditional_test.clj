(ns babashka.tmux.conditional-test
  (:require [babashka.tmux :as t]
            [babashka.tmux.control :as c]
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
            (is (= ::t/error (:type (failure #(t/if-format! server p (t/fmt "1")
                                                            ["kill-pane" "-t" "%99999"])))))
            (is (= ::t/pane-not-found
                   (:type (failure #(t/if-format! server "%99999" (t/fmt "0") write write)))))
            (is (= "before" (t/show-buffer server {:name "check"})))
            (is (= p (t/query server p "#{pane_id}")))))
        (testing "a stale pane ID cannot redirect a branch to the active pane"
          (t/kill-pane! srv q)
          (is (= ::t/pane-not-found
                 (:type (failure #(t/if-format! (c/server conn) q (t/fmt "1") write write)))))
          (is (= "before" (t/show-buffer srv {:name "check"})))))
      (c/with-connection [conn srv {:session s :read-only? true}]
        (is (= ::t/read-only-client
               (:type (failure #(t/if-format! (c/server conn) p (t/fmt "1") write)))))))))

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
          (is (= ::t/error (:type (failure #(c/command! conn ["if" "-F" "1" "unknown-command"])))))
          (is (= p (t/query server p "#{pane_id}"))))))))

(deftest conditional-validation
  (let [ok (show "ok")]
    (doseq [branch [nil [] [1] [""] "kill-pane" ["display-message" "a\nb"] ["x\u0000"]]]
      (is (= ::t/invalid-argument (:type (failure #(t/if-format! {} "%0" (t/fmt "1") branch))))))
    (doseq [condition [nil "1" (t/fmt "x\ny") (t/fmt "x\u0000")]]
      (is (= ::t/invalid-argument (:type (failure #(t/if-format! {} "%0" condition ok))))))
    (is (= ::t/invalid-argument (:type (failure #(t/if-format! {} "%0" (t/fmt "1") ok [])))))
    (doseq [target [nil "" "%01" "$0:@0.%999" "#{pane_id}"]]
      (is (= ::t/invalid-target (:type (failure #(t/if-format! {} target (t/fmt "1") ok))))))
    (with-redefs [t/list-commands (constantly [{:name "if-shell" :usage "[-t target-pane]"}])]
      (is (= ::t/unsupported (:type (failure #(t/if-format! {} "%0" (t/fmt "1") ok))))))))
