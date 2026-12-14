(ns clj-tmux.batch-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- failure [server commands]
  (try (t/batch! server commands) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- expected [& outputs]
  (mapv (fn [i out] {:index i :out out}) (range) outputs))

(defn- display [s] ["display-message" "-p" s])

(deftest ordered-results
  (let [{s :session-id} (u/session!)]
    (c/with-connection [conn *server* {:session s}]
      (doseq [srv [*server* (c/server conn)]]
        (is (= [] (t/batch! srv [])))
        (is (= (expected ";\n" "end;\n" "quote'\\;\n" "雪\n")
               (t/batch! srv (map display [";" "end;" "quote'\\;" "雪"]))))
        (is (= (expected "" "a\nb;" "" "stdin\n雪" "" ";\n" "done\n")
               (t/batch! srv [["set-buffer" "-b" "lines" "a\nb;"]
                              ["show-buffer" "-b" "lines"]
                              [{:in "stdin\n雪"} "load-buffer" "-b" "input" "-"]
                              ["show-buffer" "-b" "input"]
                              ["set-option" "-g" "@literal" ";"]
                              (display "#{@literal}")
                              (display "done")])))
        (is (= "a\nb\n" (t/tmux! srv "display-message" "-p" "a" ";" "display-message" "-p" "b"))))
      (is (= "a\nb\n" (c/command! conn ["display-message" "-p" "a" ";" "display-message" "-p" "b"]))))))

(deftest preflight
  (let [{s :session-id} (u/session!)]
    (c/with-connection [conn *server* {:session s}]
      (doseq [srv [*server* (c/server conn)]]
        (is (= :babashka.tmux/invalid-batch (:type (failure srv "not a sequence of vectors"))))
        (doseq [bad [nil [] [""] ["-L" "other"] ["a" :babashka.tmux.impl/sep]
                     ["a" nil] [{:in 42} "a"] [{:timeout-ms 0} "a"]
                     [{:escape? false} "a"] ["a" "bad\u0000arg"]]]
          (let [error (failure srv [["set-option" "-g" "@before" "ran"] bad (display "end")])]
            (is (= [:not-sent 1 [] [0 1 2]]
                   ((juxt :status :index :completed :unsent) error)))
            (is (#{:babashka.tmux/invalid-batch :babashka.tmux/invalid-argument} (:type error)))))
        (is (nil? (t/show-option srv "@before" {:scope :global})))))))

(deftest partial-failure
  (let [{s :session-id} (u/session!)]
    (c/with-connection [conn *server* {:session s}]
      (doseq [srv [*server* (c/server conn)]]
        (let [error (failure srv [(display "ok")
                                  ["set-buffer" "-b" "result" "kept"]
                                  ["capture-pane" "-p" "-t" "%9999"]
                                  ["set-buffer" "-b" "result" "overwritten"]
                                  (display "too late")])]
          (is (= [:babashka.tmux/error :failed 2 (expected "ok\n" "") [3 4]]
                 ((juxt :type :status :index :completed :unsent) error)))
          (is (seq (:err error)))
          (is (= "kept" (t/show-buffer srv {:name "result"})))))
      (testing "a failure after reading stdin does not copy the input options into ex-data"
        (let [secret "private-input"
              config (str "# " secret "\nno-such-command\n")
              error (failure (c/server conn) [[{:in config} "source-file" "-"]])]
          (is (= :babashka.tmux/error (:type error)))
          (is (not (.contains (pr-str error) secret))))))))

(deftest no-server
  (let [e (try (t/batch! *server* [["list-sessions"] ["new-session" "-d"]])
               (catch clojure.lang.ExceptionInfo e e))]
    (is (t/no-server? e))
    (is (= :babashka.tmux/no-server (:type (ex-data (ex-cause e)))))
    (is (= [0 [] [1]] ((juxt :index :completed :unsent) (ex-data e))))
    (is (false? (t/server-running? *server*)))))

(deftest batch-timeouts
  (let [{s :session-id} (u/session!)]
    (c/with-connection [conn *server* {:session s}]
      (let [srv (assoc (c/server conn) :timeout-ms 3000)]
        (testing "wait-for uses its own subprocess and per-command timeout"
          (let [e (failure srv [(display "before") [{:timeout-ms 100} "wait-for" "never"]
                                (display "after")])]
            (is (= [:babashka.tmux/timeout 100 :indeterminate 1 (expected "before\n") [2]]
                   ((juxt :type :timeout-ms :status :index :completed :unsent) e)))))
        (testing "a late control reply stays paired with its timed-out mutation"
          (t/set-buffer! srv "start" {:name "late"})
          (c/command! conn ["wait-for" "block"] {:timeout-ms 2000})
          (try
            (let [e (failure (assoc srv :timeout-ms 100)
                             [["set-buffer" "-a" "-b" "late" "+"]
                              ["set-buffer" "-a" "-b" "late" "!"]])]
              (is (= [:babashka.tmux.control/timeout 100 :indeterminate 0 [] [1]]
                     ((juxt :type :timeout-ms :status :index :completed :unsent) e))))
            (finally (t/wait-for! *server* "block" {:signal? true})))
          (is (= (expected "next\n" "start+")
                 (t/batch! srv [(display "next") ["show-buffer" "-b" "late"]]))))))))

(deftest batch-disconnect
  (let [{s :session-id} (u/session!)]
    (c/with-connection [conn *server* {:session s}]
      (let [srv (assoc (c/server conn) :timeout-ms 5000)
            fallback ["set-buffer" "-b" "test" "not\nsent"]]
        (t/set-buffer! srv "original" {:name "test"})
        (c/command! conn ["wait-for" "disconnect"] {:timeout-ms 2000})
        (try
          (let [task (future (failure srv [(display "pending") fallback]))]
            (is (u/eventually #(= 1 (count (:pending conn)))))
            (c/close! conn)
            (is (= [:babashka.tmux.control/closed :indeterminate 0 [1]]
                   ((juxt :type :status :index :unsent) (deref task 3000 nil)))))
          (finally (t/wait-for! *server* "disconnect" {:signal? true})))
        (is (= [:babashka.tmux.control/closed :not-sent 0 [0]]
               ((juxt :type :status :index :unsent) (failure srv [fallback]))))
        (is (= "original" (t/show-buffer *server* {:name "test"})))))))

(deftest concurrent-batches
  (let [{s :session-id} (u/session!)
        start (promise)]
    (c/with-connection [conn *server* {:session s}]
      (let [srv (assoc (c/server conn) :timeout-ms 3000)
            calls (mapv (fn [n]
                          (let [values (mapv #(str n "-" %) (range 20))]
                            [(apply expected (map #(str % "\n") values))
                             (future @start (t/batch! srv (map display values)))]))
                        (range 6))]
        (deliver start true)
        (doseq [[answers task] calls]
          (is (= answers (deref task 5000 :timeout))))))))

(deftest batch-workload
  (let [{s :session-id p :pane-id} (u/session!)
        commands (repeat 50 ["display-message" "-p" "-t" p "#{pane_id}"])
        answers (apply expected (repeat 50 (str p "\n")))]
    (c/with-connection [conn *server* {:session s}]
      (doseq [[transport srv] [[:control (c/server conn)] [:subprocess *server*]]]
        (let [start (System/nanoTime)
              result (t/batch! srv commands)
              ms (/ (- (System/nanoTime) start) 1e6)]
          (is (= answers result))
          (println (format "50 batch queries over %s took %.1f ms" (name transport) ms)))))))
