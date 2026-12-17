(ns clj-tmux.run-shell-test
  (:require [babashka.fs :as fs]
            [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest foreground-jobs
  (t/with-temp-server [srv]
    (let [{s :session-id p :pane-id} (t/new-session! srv {:cmd ["cat"]})
          root (fs/create-temp-dir)
          dir (fs/path root "job's #{pane_id} #[style]")
          payload "  '\" $(echo bad) $HOME ; #{pane_id} #S ##[a] #[b] #() \\ 雪  "]
      (try
        (fs/create-dirs dir)
        (spit (str (fs/path dir "test")) "in directory")
        (fs/create-sym-link (fs/path dir "my cat") (fs/which "cat"))
        (c/with-connection [conn srv {:session s}]
          (doseq [server [srv (c/server conn)]]
            (testing "program arguments and cwd are literal, including format syntax"
              (is (= {:exit 0 :out (str payload "\n;\n\n")}
                     (t/run-shell! server {:cmd ["printf" "%s\\n" payload ";" ""]})))
              (is (= {:exit 0 :out "in directory\n"}
                     (t/run-shell! server {:cwd (str dir) :cmd ["./my cat" "test"]})))
              (let [marker (fs/path root "ran")
                    result (t/run-shell! server {:cwd (str (fs/path root "missing"))
                                                 :cmd ["touch" (str marker)]})]
                (is (= 1 (:exit result)))
                (is (not (fs/exists? marker)))))
            (testing "the shell interprets trusted scripts and tmux returns line-oriented output"
              (is (= {:exit 0 :out "ok #{pane_id}\n"}
                     (t/run-shell! server {:shell "x=ok; printf '%s' \"$x #{pane_id}\";"})))
              (is (= {:exit 0 :out ""}
                     (t/run-shell! server {:shell "echo hidden >&2"})))
              (let [{:keys [out exit]} (t/run-shell! server {:shell "printf partial; exit 7"})]
                (is (= 7 exit))
                (is (str/starts-with? out "partial\n"))
                (is (str/ends-with? out "returned 7\n")))
              (let [opts {:shell "echo out; echo err >&2" :include-stderr? true}]
                (if (t/supports-flag? server "run-shell" "-E")
                  (is (= {:exit 0 :out "out\nerr\n"} (t/run-shell! server opts)))
                  (is (= :clj-tmux.core/unsupported (:type (failure #(t/run-shell! server opts))))))))
            (is (false? (:in-mode? (t/pane server p))))
            (is (= p (t/query server p "#{pane_id}"))))
          (testing "a waiting job leaves the control connection usable"
            (let [server (c/server conn)
                  job (future
                        (t/run-shell! server
                                      {:cmd ["sh" "-c" "touch ready; exec tmux -S \"$1\" wait-for release-job"
                                             "sh" (:socket-path srv)]
                                       :cwd (str root) :timeout-ms 5000}))]
              (is (u/eventually #(fs/exists? (fs/path root "ready"))))
              (is (not (realized? job)))
              (is (= p (t/query server p "#{pane_id}")))
              (t/wait-for! server "release-job" {:signal? true})
              (is (= {:exit 0 :out ""} (deref job 5000 :timeout)))
              (is (= :clj-tmux.core/timeout (:type (failure #(t/run-shell! server {:cmd ["sleep" "1"]
                                                                         :timeout-ms 25})))))
              (is (= p (t/query server p "#{pane_id}"))))))
        (c/with-connection [observer srv {:session s :read-only? true}]
          (is (= :clj-tmux.core/read-only-client
                 (:type (failure #(t/run-shell! (c/server observer) {:shell "true"}))))))
        (finally (fs/delete-tree root))))))

(deftest raw-job-replies
  (t/with-temp-server [srv]
    (let [{s :session-id} (t/new-session! srv {:cmd ["cat"]})]
      (c/with-connection [conn srv {:session s}]
        (let [server (c/server conn)
              calls (mapv (fn [n]
                            (future
                              (let [nested (str "display-message -p " n)]
                                (case (mod n 3)
                                  0 (c/command! conn ["run" "-C" nested])
                                  1 (t/tmux! server "run-shell" "-C" nested)
                                  2 (c/command! conn ["display-message" "-p" (str n)])))))
                          (range 12))]
          (is (= (mapv #(str % "\n") (range 12)) (mapv deref calls)))
          (is (= "done\n" (c/command! conn ["run-shell" "printf done"]))))))))

(deftest job-validation
  (doseq [opts [nil {} {:cmd "echo"} {:cmd []} {:cmd [""]} {:cmd ["-bad"]}
                {:cmd ["echo" "a\u0000b"]} {:cmd ["cat" nil]} {:shell " "}
                {:shell (t/fmt "true")} {:cmd ["cat"] :shell "true"}
                {:cmd ["cat"] :cwd "relative"} {:shell "echo" :include-stderr? 1}
                {:shell "echo" :background? true} {:shell "echo" :target "%0"}]]
    (is (= :clj-tmux.core/invalid-argument (:type (failure #(t/run-shell! {} opts))))))
  (with-redefs [t/list-commands (constantly [])]
    (is (= :clj-tmux.core/unsupported (:type (failure #(t/run-shell! {} {:shell "true"})))))))
