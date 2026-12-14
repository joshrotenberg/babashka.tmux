(ns clj-tmux.control-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.impl :as impl]
            [clj-tmux.io :as io]
            [clj-tmux.test-util :as u :refer [*server*]]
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

(deftest protocol-lines-test
  (let [long-line (str (apply str (repeat 8191 "x")) "\r")
        input (str long-line "\n\nfirst\rsecond\n%end 1 2 1")
        next-line (#'c/protocol-line-reader (java.io.StringReader. input))]
    (is (= long-line (next-line)))
    (is (= "" (next-line)))
    (is (= "first\rsecond" (next-line)))
    (is (nil? (next-line)) "EOF cannot complete a partial reply guard")))

(deftest reader-failure-test
  (doseq [broken? [true false]]
    (let [reader (java.io.BufferedReader. (java.io.StringReader. "%begin 1 2 1\npartial\n"))
          response (promise)
          exit (promise)
          conn {:reader reader
                :notifications (java.util.concurrent.LinkedBlockingQueue.)
                :pending (doto (java.util.concurrent.LinkedBlockingQueue.) (.add response))
                :listeners (atom {:test #(deliver exit %)})
                :closed (promise) :ready (promise) :done (promise)}]
      (when broken? (.close reader))
      (#'c/reader-loop conn)
      (#'c/dispatch-loop conn)
      (is (not (c/open? conn)))
      (is (= {:closed? true} (deref response 0 nil)))
      (is (= :exit (:type (deref exit 0 nil))))
      (is (not (str/blank? (:reason (deref exit 0 nil)))))
      (is (realized? (:done conn))))))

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
      (is (= :babashka.tmux.control/closed (:type (ex-data (try (c/command! conn ["display-message" "-p" "x"]) nil
                                             (catch clojure.lang.ExceptionInfo e e)))))))))

(deftest response-guard-test
  (let [[conn {:keys [pane-id]}] (connect!)]
    (try
      (doseq [line ["%end 1 2 1" "%error 1 2 1"]]
        (is (= (str line "\n") (c/command! conn ["display-message" "-p" "-l" line]))))
      (t/send-keys! *server* pane-id "%end 1 2 1" {:literal? true})
      (is (u/screen-contains? *server* pane-id "%end 1 2 1"))
      (is (= (t/capture-pane *server* pane-id)
             (t/capture-pane (c/server conn) pane-id)))
      (finally (c/close! conn)))))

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
    (is (= :babashka.tmux.control/attach-failed (:type (ex-data e))))
    (is (str/includes? (ex-message e) "nope")))
  (testing "a client that exits without an attach response or stderr"
    (let [e (try (c/connect (assoc *server* :tmux "true"))
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= :babashka.tmux.control/attach-failed (:type (ex-data e))))
      (is (str/includes? (ex-message e) "exited before")))))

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
      (testing "repeated queries return the same ID on both transports"
        (let [time-ms (fn [s]
                        (let [t0 (System/nanoTime)
                              ids (set (repeatedly 100 #(t/query s pane-id "#{pane_id}")))
                              elapsed (/ (- (System/nanoTime) t0) 1e6)]
                          (is (= #{pane-id} ids))
                          elapsed))
              ctl (time-ms srv)
              sub (time-ms *server*)]
          (println (format "100 queries: control %.1f ms, subprocess %.1f ms" ctl sub))))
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

(deftest listener-query-and-close-test
  (let [[conn {:keys [pane-id]}] (connect!)
        srv (assoc (c/server conn) :timeout-ms 1000)
        result (promise)
        events (atom [])]
    (try
      (c/add-listener! conn :query
                       (fn [{:keys [type pane]}]
                         (when (#{:output :exit} type) (swap! events conj type))
                         (when (and (= :output type) (not (realized? result)))
                           (deliver result
                                    (try (let [id (t/query srv pane "#{pane_id}")]
                                           (c/close! conn)
                                           id)
                                         (catch Exception e (ex-data e)))))))
      (t/send-keys! *server* pane-id "observe" {:literal? true})
      (is (= pane-id (deref result 3000 :timeout)))
      (is (not (c/open? conn)))
      (is (u/eventually #(= :exit (last @events))))
      (finally (c/close! conn)))
    (is (= :output (first @events)))
    (is (= 1 (count (filter #{:exit} @events))))))

(deftest pending-shutdown-test
  (doseq [failure [:close :write]]
    (let [[conn {:keys [pane-id]}] (connect!)
          gate (str "shutdown-" (name failure))
          exits (atom [])
          query (fn [client]
                  (try (c/command! client ["display-message" "-p" "pending"] {:timeout-ms 5000})
                       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
      (try
        (c/add-listener! conn :exit #(when (= :exit (:type %)) (swap! exits conj (:reason %))))
        ;; Each case needs its own channel. A signal after detach can
        ;; otherwise wake the next wait on the same server.
        (c/command! conn ["wait-for" gate] {:timeout-ms 2000})
        (let [calls [(future (query conn)) (future (query conn))]]
          (is (u/eventually #(= 2 (count (:pending conn)))))
          (case failure
            :close (c/close! conn)
            :write (let [broken (doto (java.io.BufferedWriter. (java.io.StringWriter.)) (.close))]
                     (is (= :babashka.tmux.control/closed (query (assoc conn :writer broken))))))
          (is (not (c/open? conn)))
          (is (= [:babashka.tmux.control/closed :babashka.tmux.control/closed] (mapv #(deref % 2000 :timeout) calls))))
        (finally
          (t/wait-for! *server* gate {:signal? true})
          (c/close! conn)))
      (is (= [(case failure
                :close "Control connection closed"
                :write "Control connection write failed")] @exits))
      (is (= pane-id (t/query *server* pane-id "#{pane_id}"))))))

(deftest notification-backlog-test
  (let [{:keys [session-id pane-id]} (u/session!)
        conn (c/connect *server* {:session session-id :notification-limit 2})
        entered (promise)
        release (promise)
        exit (promise)]
    (try
      (c/add-listener! conn :slow
                       (fn [{:keys [type reason]}]
                         (case type
                           :output (do (deliver entered true) (deref release 5000 nil))
                           :exit (deliver exit reason)
                           nil)))
      (t/send-keys! *server* pane-id "start")
      (is (true? (deref entered 2000 false)))
      (is (u/eventually #(if (c/open? conn)
                           (t/send-keys! *server* pane-id "x")
                           true)))
      (finally (deliver release true) (c/close! conn)))
    (is (= "Control notification queue full" (deref exit 2000 :timeout)))
    (is (t/has-session? *server* session-id))))

(deftest late-response-test
  (let [[conn {:keys [pane-id]}] (connect!)
        srv (c/server conn)]
    (try
      ;; Hold the control client's command queue so the next reply comes late.
      ;; The public wait-for! wrapper normally avoids this by using a subprocess.
      (c/command! conn ["wait-for" "gate"] {:timeout-ms 2000})
      (try
        (let [err (try (t/tmux! srv {:timeout-ms 100} "display-message" "-p" "late")
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (= :babashka.tmux.control/timeout (:type err))))
        (finally (t/wait-for! srv "gate" {:signal? true})))
      (is (= pane-id (t/query (assoc srv :timeout-ms 2000) pane-id "#{pane_id}")))
      (finally (c/close! conn)))))
