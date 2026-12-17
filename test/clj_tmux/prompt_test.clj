(ns clj-tmux.prompt-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u]
            [clojure.test :refer [deftest is testing]]))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest terminal-prompt
  (t/with-temp-server [srv]
    (t/with-temp-server [outer]
      (let [{a :session-id} (t/new-session! srv {:name "sender" :cmd ["cat"]})
            {b :session-id} (t/new-session! srv {:name "target" :cmd ["cat"]})
            term (u/attach-terminal! outer srv b)
            client (u/eventually #(some :name (t/list-clients srv {:target b})))
            label "Name, #{pane_id} #[bold] %Y"
            initial "it's $HOME, #{pane_id} %Y #[bold]"
            answer "  雪 '\" ; set-buffer -b check bad ; # \\ $HOME %% %1 #{pane_id}  "]
        (is (u/screen-contains? outer term "[target]"))
        (t/set-buffer! srv "before" {:name "check"})
        (c/with-connection [conn srv {:session a}]
          (doseq [server [srv (c/server conn)]]
            (testing "literal label and editable default on the requested terminal"
              (let [result (t/command-prompt! server client label {:initial initial})]
                (is (u/screen-contains? outer term (str label " " initial)))
                (is (= "sender" (t/query (c/server conn) a "#{session_name}")))
                (t/send-keys! outer term "Enter")
                (is (= initial (deref result 3000 :timeout)))))
            (testing "only submitted data comes back, with whitespace intact"
              (let [result (t/command-prompt! server client "Reply")]
                (is (u/screen-contains? outer term "Reply"))
                (t/send-keys! outer term answer {:literal? true})
                (t/send-keys! outer term "Enter")
                (is (= answer (deref result 3000 :timeout)))
                (is (= "before" (t/show-buffer srv {:name "check"})))))
            (testing "an empty response and cancellation are distinct"
              (doseq [[key expected] [["Enter" ""] ["Escape" nil]]]
                (let [result (t/command-prompt! server client key)]
                  (is (u/screen-contains? outer term key))
                  (t/send-keys! outer term key)
                  (is (= expected (deref result 3000 :timeout)))))))
          (testing "terminal loss releases the waiter and rejects subsequent prompts"
            (let [server (c/server conn)
                  result (t/command-prompt! server client "Leaving")]
              (is (u/screen-contains? outer term "Leaving"))
              (t/detach-client! srv {:client client})
              (is (nil? (deref result 4000 :timeout)))
              (is (= :clj-tmux.core/client-not-found (:type (failure #(t/command-prompt! server client label)))))
              (is (= "sender" (t/query server a "#{session_name}"))))))))))

(deftest prompt-validation
  (doseq [[label initial] [["" ""] ["bad\nlabel" ""] [(t/fmt "name") ""]
                           ["name" nil] ["name" "bad\rinput"] ["name" "\u0000"]]]
    (is (= :clj-tmux.core/invalid-argument
           (:type (failure #(t/command-prompt! {} "term" label {:initial initial}))))))
  (with-redefs [t/list-clients (constantly [{:name "c" :control-mode "1"}
                                           {:name "r" :tty "r" :readonly? true}
                                           {:name "term" :tty "term"}])
                t/list-commands (constantly [{:name "command-prompt" :usage "[-t target-client]"}])]
    (is (= :clj-tmux.core/invalid-target (:type (failure #(t/command-prompt! {} "c" "Name")))))
    (is (= :clj-tmux.core/read-only-client (:type (failure #(t/command-prompt! {} "r" "Name")))))
    (is (= :clj-tmux.core/unsupported (:type (failure #(t/command-prompt! {} "term" "Name")))))))
