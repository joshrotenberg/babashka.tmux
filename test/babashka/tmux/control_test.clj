(ns babashka.tmux.control-test
  (:require [babashka.tmux :as t]
            [babashka.tmux.control :as c]
            [babashka.tmux.impl :as impl]
            [babashka.tmux.io :as io]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- connect! []
  (let [{:keys [session-id] :as ids} (u/session! {:width 100 :height 30})]
    [(c/connect *server* {:session session-id}) ids]))

;;;; Pure parts

(deftest quote-arg-test
  (is (= "'abc'" (c/quote-arg "abc")))
  (is (= "'it'\"'\"'s'" (c/quote-arg "it's")))
  (is (= "display-message '-p' 'x'" (c/command-line ["display-message" "-p" "x"])))
  (is (thrown? clojure.lang.ExceptionInfo (c/command-line ["set-buffer" "a\nb"]))))

(deftest split-commands-test
  (let [s impl/sep]
    (is (= [["a" "1"]] (c/split-commands ["a" "1"])))
    (is (= [["a" "1"] ["b"]] (c/split-commands ["a" "1" s "b"])))
    (is (= [["a"] ["b"]] (c/split-commands [s "a" s s "b" s])))
    (is (= [["a" ";"]] (c/split-commands ["a" ";"])) "a \";\" string is data")))

(deftest decode-output-test
  (let [s "hÃ©\\001\\134\\015\\012x"]
    (is (= "hé\u0001\\\r\nx" (String. (c/decode-output s) "UTF-8"))))
  (testing "a backslash not followed by three octal digits is a byte"
    (is (= "a\\9" (String. (c/decode-output "a\\9") "UTF-8")))))

(deftest parse-notification-test
  (is (= {:type :window-add :args ["@3"] :line "%window-add @3"}
         (c/parse-notification "%window-add @3")))
  (let [{:keys [type pane bytes]} (c/parse-notification "%output %12 a\\134b")]
    (is (= [:output "%12" "a\\b"] [type pane (String. ^bytes bytes "UTF-8")])))
  (let [{:keys [type pane bytes]} (c/parse-notification "%extended-output %2 1234 : hi")]
    (is (= [:output "%2" "hi"] [type pane (String. ^bytes bytes "UTF-8")])))
  (is (= {:type :exit :args [] :line "%exit"} (c/parse-notification "%exit"))))

;;;; Against tmux

(deftest command-test
  (let [[conn] (connect!)]
    (try
      (is (c/open? conn))
      (is (= "x\n" (c/command! conn ["display-message" "-p" "x"])))
      (is (= "one\ntwo\n" (c/command! conn ["display-message" "-p" "one" ";" "display-message" "-p" "two"])))
      (testing "errors"
        (let [e (try (c/command! conn ["no-such-command"]) nil (catch clojure.lang.ExceptionInfo e e))]
          (is (= :babashka.tmux/error (:type (ex-data e))))
          (is (= 1 (:exit (ex-data e))))
          (is (str/includes? (:err (ex-data e)) "unknown command")))
        (is (= "still\n" (c/command! conn ["display-message" "-p" "still"])) "the connection survives an error"))
      (finally (c/close! conn)))
    (testing "closed"
      (is (not (c/open? conn)))
      (is (= ::c/closed (:type (ex-data (try (c/command! conn ["display-message" "-p" "x"]) nil
                                             (catch clojure.lang.ExceptionInfo e e)))))))))

(deftest quoting-test
  (let [[conn] (connect!)]
    (try
      (doseq [v ["it's" "say \"hi\"" "$HOME" "~" "~/x" "#{session_name}" "{ a }" "a;" ";" "x ; y"
                 "back\\slash" "a\\;" "ünïcødé €" "-p" "--" "" "  spaces  " "%1" "\ttab"]]
        (t/set-option! (c/server conn) "@v" v {:scope :global})
        (is (= v (t/show-option *server* "@v" {:scope :global})) (pr-str v)))
      (finally (c/close! conn)))))

(deftest attach-failure-test
  (u/session!)
  (let [e (try (c/connect *server* {:session "=nope"}) nil (catch clojure.lang.ExceptionInfo e e))]
    (is (= ::c/attach-failed (:type (ex-data e))))
    (is (str/includes? (ex-message e) "nope"))))

(deftest ignore-size-test
  (let [[conn {:keys [pane-id]}] (connect!)]
    (try
      (c/command! conn ["display-message" "-p" "x"])
      (Thread/sleep 200)
      (is (= [100 30] ((juxt :width :height) (t/pane *server* pane-id))))
      (finally (c/close! conn)))))

(deftest transport-test
  (let [[conn {:keys [session-id pane-id]}] (connect!)
        srv (c/server conn)]
    (try
      (testing "the API gives the same results over control mode"
        ;; :layout is left out: tmux 3.8 formats window_layout as JSON for
        ;; some clients and in the classic form for others.
        (doseq [f [#(t/list-sessions %)
                   #(map (fn [w] (dissoc w :layout)) (t/list-windows % {:all? true}))
                   #(t/list-panes % {:all? true})
                   #(t/pane % pane-id)
                   #(t/query % pane-id "#{session_name} #{pane_id}")
                   #(t/show-options % {:scope :server})
                   #(t/show-environment % {:global? true})
                   #(t/has-session? % session-id)
                   #(t/has-session? % "=nope")
                   #(t/capture-pane % pane-id {:escapes? true})]]
          (is (= (f *server*) (f srv)))))
      (testing "changes made over control mode"
        (let [{w :window-id p :pane-id} (t/new-window! srv {:target session-id :name "ctl" :cmd ["cat"]})]
          (is (= "ctl" (:name (first (filter #(= w (:id %)) (t/list-windows *server* {:all? true}))))))
          (t/send-keys! srv p "typed; over control" {:literal? true})
          (is (u/screen-contains? *server* p "typed; over control"))
          (t/split-window! srv p {:cmd ["cat"]})
          (is (= 2 (count (t/list-panes *server* {:target w}))))))
      (testing "stdin and line breaks fall back to a subprocess"
        (t/load-buffer! srv "from stdin\n" {:name "in"})
        (t/set-buffer! srv "a\nb" {:name "lf"})
        (is (= "from stdin\n" (t/show-buffer srv {:name "in"})))
        (is (= "a\nb" (t/show-buffer srv {:name "lf"}))))
      (testing "errors keep their shape"
        (let [e (try (t/capture-pane srv "%999") nil (catch clojure.lang.ExceptionInfo e e))]
          (is (= :babashka.tmux/error (:type (ex-data e))))))
      (testing "timing"
        (let [time-ms (fn [s] (let [t0 (System/nanoTime)]
                                (dotimes [_ 100] (t/query s pane-id "#{pane_id}"))
                                (/ (- (System/nanoTime) t0) 1e6)))
              ctl (time-ms srv)
              sub (time-ms *server*)]
          (println (format "100 queries: control %.1f ms, subprocess %.1f ms" ctl sub))
          (is (< ctl sub))))
      (testing "kill-server works and ends the connection"
        (is (true? (t/kill-server! srv)))
        (is (u/eventually #(not (c/open? conn)) 3000)))
      (finally (c/close! conn)))))

(deftest concurrency-test
  (let [[conn] (connect!)]
    (try
      (let [results (doall (for [i (range 8)]
                             (future (doall (for [j (range 50)]
                                              (= (str i "-" j "\n")
                                                 (c/command! conn ["display-message" "-p" (str i "-" j)])))))))]
        (is (every? true? (mapcat deref results))))
      (finally (c/close! conn)))))

(deftest notifications-test
  (let [[conn {:keys [session-id pane-id]}] (connect!)
        notes (atom [])]
    (c/add-listener! conn :t #(swap! notes conj %))
    (try
      (testing "output is decoded, including control bytes, backslashes and UTF-8"
        (t/send-keys! *server* pane-id "hé\\ €" {:literal? true})
        (is (u/eventually #(str/includes? (apply str (map :text (filter (comp #{:output} :type) @notes))) "hé\\ €")))
        (is (every? #(= pane-id (:pane %)) (filter (comp #{:output} :type) @notes))))
      (testing "other notifications"
        (let [{:keys [window-id]} (t/new-window! *server* {:target session-id :cmd ["cat"]})]
          (is (u/eventually #(some (fn [n] (and (= :window-add (:type n)) (= [window-id] (:args n)))) @notes)))))
      (testing "remove-listener!"
        (c/remove-listener! conn :t)
        (reset! notes [])
        (t/send-keys! *server* pane-id "quiet" {:literal? true})
        (Thread/sleep 200)
        (is (empty? @notes)))
      (testing "the session ending closes the connection"
        (let [exits (atom [])]
          (c/add-listener! conn :exit #(when (= :exit (:type %)) (swap! exits conj %)))
          (t/kill-session! *server* session-id)
          (is (u/eventually #(seq @exits) 3000))
          (is (u/eventually #(not (c/open? conn)) 3000))))
      (finally (c/close! conn)))))

(deftest output-source-test
  (let [[conn {:keys [pane-id]}] (connect!)
        got (atom [])
        w (io/watch *server* pane-id {:sources [(c/output-source conn)]
                                      :handlers {:f (io/handler nil (fn [s ev] (io/result s ev)))}
                                      :on-event (fn [_ ev] (swap! got conj ev))})]
    (try
      (t/send-keys! *server* pane-id "streamed ü" {:literal? true})
      (is (u/eventually #(str/includes? (apply str (map :text (filter (comp #{:output} :type) @got))) "streamed ü")))
      (c/close! conn)
      (is (u/eventually #(some (comp #{:disconnected} :type) @got)))
      (finally (io/stop! w) (c/close! conn)))))
