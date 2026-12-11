(ns babashka.tmux.config-test
  (:require [babashka.tmux :as t]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(deftest options-test
  (let [{:keys [session-id window-id pane-id]} (u/session!)]
    (testing "scopes"
      (t/set-option! *server* "@s" "server" {:scope :server})
      (t/set-option! *server* "@g" "global" {:scope :global})
      (t/set-option! *server* "@x" "session" {:target session-id})
      (t/set-option! *server* "@x" "window" {:scope :window :target window-id})
      (t/set-option! *server* "@x" "pane" {:scope :pane :target pane-id})
      (is (= "server" (t/show-option *server* "@s" {:scope :server})))
      (is (= "global" (t/show-option *server* "@g" {:scope :global})))
      (is (= "session" (t/show-option *server* "@x" {:target session-id})))
      (is (= "window" (t/show-option *server* "@x" {:scope :window :target window-id})))
      (is (= "pane" (t/show-option *server* "@x" {:scope :pane :target pane-id}))))
    (testing "built-in options and keywords"
      (t/set-option! *server* :history-limit 1234 {:scope :global})
      (is (= "1234" (t/show-option *server* :history-limit {:scope :global}))))
    (testing "unset and missing options are nil"
      (t/unset-option! *server* "@x" {:target session-id})
      (is (nil? (t/show-option *server* "@x" {:target session-id})))
      (is (nil? (t/show-option *server* "@never" {:scope :global}))))
    (testing "append and only-if-unset"
      (t/set-option! *server* "@g" "+more" {:scope :global :append? true})
      (is (= "global+more" (t/show-option *server* "@g" {:scope :global})))
      (t/set-option! *server* "@g" "ignored" {:scope :global :only-if-unset? true})
      (is (= "global+more" (t/show-option *server* "@g" {:scope :global}))))
    (testing "format expansion"
      (t/set-option! *server* "@f" "#{session_id}" {:target session-id :format? true})
      (is (= session-id (t/show-option *server* "@f" {:target session-id}))))
    (testing "show-options"
      (t/set-option! *server* "@q" "a \"b\" c" {:scope :global})
      (let [opts (t/show-options *server* {:scope :global})]
        (is (= "a \"b\" c" (get opts "@q")))
        (is (= "1234" (get opts "history-limit")))))
    (testing "inherited"
      (is (= "global+more" (t/show-option *server* "@g" {:target session-id :inherited? true}))))
    (testing "unknown scope"
      (is (thrown? clojure.lang.ExceptionInfo (t/show-options *server* {:scope :nope}))))))

(deftest environment-test
  (let [{:keys [session-id pane-id]} (u/session!)]
    (t/set-environment! *server* "BBT_G" "g" {:global? true})
    (t/set-environment! *server* "BBT_S" "a b" {:target session-id})
    (is (= "g" (get (t/show-environment *server* {:global? true}) "BBT_G")))
    (is (= "a b" (get (t/show-environment *server* {:target session-id}) "BBT_S")))
    (testing "new processes get it"
      (let [{p :pane-id} (t/new-window! *server* {:target session-id :shell "echo \"[$BBT_S][$BBT_G]\"; cat"})]
        (is (u/screen-contains? *server* p "[a b][g]"))))
    (testing "remove marks a variable for removal"
      (t/unset-environment! *server* "BBT_S" {:target session-id :remove? true})
      (is (contains? (t/show-environment *server* {:target session-id}) "BBT_S"))
      (is (nil? (get (t/show-environment *server* {:target session-id}) "BBT_S"))))
    (testing "unset deletes it"
      (t/unset-environment! *server* "BBT_S" {:target session-id})
      (is (not (contains? (t/show-environment *server* {:target session-id}) "BBT_S"))))
    (is pane-id)))

(deftest hooks-test
  (let [{:keys [session-id]} (u/session!)]
    (t/set-hook! *server* "after-new-window" "set-option -g @hooked yes" {:target session-id})
    (is (= {"after-new-window[0]" "set-option -g @hooked yes"} (t/show-hooks *server* {:target session-id})))
    (t/new-window! *server* {:target session-id :cmd ["cat"]})
    (is (u/eventually #(= "yes" (t/show-option *server* "@hooked" {:scope :global}))))
    (t/set-hook! *server* "after-new-window" "set-option -g @second yes" {:target session-id :append? true})
    (is (= 2 (count (t/show-hooks *server* {:target session-id}))))
    (t/set-hook! *server* "session-renamed" "set-option -g @ran yes" {:target session-id})
    (t/run-hook! *server* "session-renamed" {:target session-id})
    (is (u/eventually #(= "yes" (t/show-option *server* "@ran" {:scope :global}))))
    (t/unset-hook! *server* "after-new-window" {:target session-id})
    (t/unset-hook! *server* "session-renamed" {:target session-id})
    (is (= {} (t/show-hooks *server* {:target session-id}))))
  (testing "global window hooks"
    (t/set-hook! *server* "pane-died" "run-shell true" {:scope :global-window})
    (is (= {"pane-died[0]" "run-shell true"} (t/show-hooks *server* {:scope :global-window})))))

(deftest wait-for-test
  (u/session!)
  (let [waiter (future (t/wait-for! *server* "chan") :woke)]
    (Thread/sleep 200)
    (is (not (realized? waiter)))
    (t/wait-for! *server* "chan" {:signal? true})
    (is (= :woke (deref waiter 3000 :timeout))))
  (testing "locks"
    (t/wait-for! *server* "lock" {:lock? true})
    (let [locker (future (t/wait-for! *server* "lock" {:lock? true}) :locked)]
      (Thread/sleep 200)
      (is (not (realized? locker)))
      (t/wait-for! *server* "lock" {:unlock? true})
      (is (= :locked (deref locker 3000 :timeout)))
      (t/wait-for! *server* "lock" {:unlock? true}))))

(deftest query-test
  (let [{:keys [session-id pane-id]} (u/session! {:name "q"})]
    (is (= "q" (t/query *server* pane-id "#{session_name}")))
    (is (= (str session-id " " pane-id) (t/query *server* pane-id "#{session_id} #{pane_id}")))))
