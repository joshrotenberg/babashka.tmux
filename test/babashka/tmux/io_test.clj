(ns babashka.tmux.io-test
  (:require [babashka.fs :as fs]
            [babashka.tmux :as t]
            [babashka.tmux.impl :as impl]
            [babashka.tmux.io :as io]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- screen [at text]
  {:type :screen :pane "%0" :at at :text text :lines (str/split-lines text)})

(defn- tick [at]
  {:type :tick :pane "%0" :at at})

(def forward
  "A handler that only forwards events."
  (io/handler nil (fn [s ev] (io/result s ev))))

;;;; Handlers, without tmux

(deftest compose-test
  (let [tag (fn [k] (io/handler 0 (fn [n ev] (io/result (inc n) (update ev :seen (fnil conj []) k)))))
        h (io/compose (tag :a) (tag :b))
        {:keys [state emitted]} (io/replay h [(tick 1) (tick 2)])]
    (is (= [2 2] state))
    (is (= [[:a :b] [:a :b]] (map :seen emitted))))
  (testing "a handler's emits feed the next handler"
    (let [dup (io/handler nil (fn [s ev] (io/result s ev ev)))
          {:keys [state emitted]} (io/replay (io/compose dup (io/handler 0 (fn [n ev] (io/result (inc n) ev))))
                                             [(tick 1)])]
      (is (= [nil 2] state))
      (is (= 2 (count emitted))))))

(deftest strip-ansi-test
  (let [{:keys [emitted]} (io/replay (io/strip-ansi)
                                     [(screen 1 "\u001b[1mbold\u001b[0m\n\u001b[38;5;196mred\u001b[m")
                                      {:type :output :text "\u001b]0;title\u0007plain\u001b(B"}])]
    (is (= "bold\nred" (:text (first emitted))))
    (is (= ["bold" "red"] (:lines (first emitted))))
    (is (= "plain" (:text (second emitted))))))

(deftest diff-test
  (let [{:keys [emitted state]} (io/replay (io/diff) [(screen 1 "a\nb") (screen 2 "a\nc\nd") (screen 3 "a\nc\nd")])
        changed (filter #(= :changed (:type %)) emitted)]
    (is (= [[[0 "a"] [1 "b"]] [[1 "c"] [2 "d"]]] (map :lines changed)))
    (is (= ["a" "c" "d"] state))
    (is (= 5 (count emitted)) "three screens forwarded, two :changed")))

(deftest stable-test
  (let [{:keys [emitted state]} (io/replay (io/stable {:ms 500})
                                           [(screen 0 "x") (tick 100) (tick 600) (tick 700)
                                            (screen 800 "y") (tick 900) (tick 1400)])
        stables (filter #(= :stable (:type %)) emitted)]
    (is (= [600 1400] (map :at stables)) "once per quiet period")
    (is (:stable? state))))

(deftest matcher-test
  (let [h (io/matcher {:prompt #"(?m)^> $" :done "DONE" :long (fn [t] (when (> (count t) 10) :long))})
        {:keys [emitted state]} (io/replay h [(screen 1 "> ") (screen 2 "working") (screen 3 "DONE, all good\n> ")])
        edges (map (juxt :type :name) (remove #(= :screen (:type %)) emitted))]
    (is (= [[:match :prompt] [:unmatch :prompt]] (take 2 edges)))
    (is (= #{[:match :prompt] [:match :done] [:match :long]} (set (drop 2 edges))))
    (is (= 5 (count edges)))
    (is (= #{:prompt :done :long} (set (keys (:matches state)))))
    (is (= "DONE" (get-in state [:matches :done])))))

(deftest utf8-boundary-test
  (let [f impl/complete-utf8-length
        bs (.getBytes "aü€😀" "UTF-8")]
    (is (= 10 (count bs)))
    (doseq [[n expected] [[1 1] [2 1] [3 3] [4 3] [5 3] [6 6] [7 6] [8 6] [9 6] [10 10]]]
      (is (= expected (f bs n)) (str "prefix of " n " bytes")))))

;;;; Strategies, without tmux

(deftest sanitize-test
  (let [seen (atom nil)
        s (io/sanitize (fn [_ _ text] (reset! seen text) {:status :sent}))]
    (is (= {:status :sent} (s nil "%0" "a\r\nb\rc\td")))
    (is (= "a\nb\nc\td" @seen))
    (doseq [bad ["\u001b[201~" "a\u0007" "\u007f" "\u0000"]]
      (let [e (try (s nil "%0" bad) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :not-sent (:status (ex-data e))) (pr-str bad))))))

(deftest submit-without-sending-key-test
  (let [ok (fn [_ _ _] {:status :sent})]
    (testing "a failed delivery is reported, not thrown"
      (is (= :not-sent (:status ((io/submit (io/sanitize ok)) nil "%0" "\u0000")))))
    (testing "verify times out"
      (is (= {:status :sent-not-submitted :reason :verify}
             ((io/submit ok {:verify (constantly false) :verify-timeout-ms 100}) nil "%0" "x"))))
    (testing "guard refuses"
      (is (= {:status :sent-not-submitted :reason :guard}
             ((io/submit ok {:guard (constantly false)}) nil "%0" "x"))))))

;;;; Watcher against tmux

(defn- events-atom []
  (let [a (atom [])]
    [a (fn [k ev] (swap! a conj [k ev]))]))

(deftest watch-await-test
  (let [{:keys [pane-id]} (u/session!)
        w (io/watch *server* pane-id
                    {:sources [(io/capture-source {:interval-ms 25})]
                     :handlers {:m (io/compose (io/stable {:ms 150}) (io/matcher {:hello "hello"}))}})]
    (try
      (t/send-keys! *server* pane-id "hello" {:literal? true})
      (let [[st m] (io/await w :m (fn [[st m]] (and (:stable? st) (get-in m [:matches :hello])))
                             {:timeout-ms 5000})]
        (is (:stable? st))
        (is (= "hello" (get-in m [:matches :hello]))))
      (testing "next-event sees only new events"
        (let [f (future (io/next-event w :m #(= :stable (:type %)) {:timeout-ms 5000}))]
          (Thread/sleep 100)
          (t/send-keys! *server* pane-id " again" {:literal? true})
          (is (= :stable (:type @f)))))
      (testing "timeout"
        (let [e (try (io/await w :m (constantly false) {:timeout-ms 100}) nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :babashka.tmux.io/timeout (:type (ex-data e))))))
      (finally (io/stop! w)))))

(deftest screen-and-exit-test
  (let [{:keys [pane-id]} (t/new-session! *server* {:shell "printf 'one\\n'; sleep 0.5; exit 4"
                                                    :width 40 :height 5})
        _ (t/set-option! *server* "remain-on-exit" "on" {:scope :pane :target pane-id})
        [evs on-event] (events-atom)
        w (io/watch *server* pane-id {:sources [(io/capture-source {:interval-ms 25})]
                                      :handlers {:f forward}
                                      :on-event on-event})]
    (try
      (is (u/eventually #(some (fn [[_ e]] (= :exit (:type e))) @evs) 5000))
      (let [screens (filter #(= :screen (:type %)) (map second @evs))
            exit (first (filter #(= :exit (:type %)) (map second @evs)))]
        (is (= "one" (first (:lines (first screens)))))
        (is (= [40 5] (:size (first screens))))
        (is (= pane-id (:pane (first screens))))
        (is (number? (:at (first screens))))
        (is (= 4 (:status exit))))
      (finally (io/stop! w)))))

(deftest gone-test
  (let [{:keys [pane-id]} (u/session!)
        {other :pane-id} (t/split-window! *server* pane-id {:cmd ["cat"]})
        [evs on-event] (events-atom)
        w (io/watch *server* other {:sources [(io/capture-source {:interval-ms 25})]
                                    :handlers {:f forward}
                                    :on-event on-event})]
    (try
      (Thread/sleep 100)
      (t/kill-pane! *server* other)
      (is (u/eventually #(some (fn [[_ e]] (and (= :exit (:type e)) (:gone? e))) @evs) 3000))
      (finally (io/stop! w)))))

(deftest pipe-source-test
  (let [{:keys [pane-id]} (u/session!)
        [evs on-event] (events-atom)
        w (io/watch *server* pane-id {:sources [(io/pipe-source {:interval-ms 25})]
                                      :handlers {:f forward}
                                      :on-event on-event})
        text #(apply str (map (comp :text second) @evs))]
    (try
      (Thread/sleep 100)
      (t/send-keys! *server* pane-id "piped ü €" {:literal? true})
      (t/send-keys! *server* pane-id "Enter")
      (is (u/eventually #(str/includes? (text) "piped ü €") 3000) (pr-str (text)))
      (is (every? #(= :output (:type (second %))) @evs))
      (finally (io/stop! w)))))

(deftest recorder-replay-test
  (let [{:keys [pane-id]} (u/session!)
        f (str (fs/create-temp-file {:suffix ".edn"}))
        rules {:a "alpha" :b #"beta \d"}
        w (io/watch *server* pane-id
                    {:sources [(io/capture-source {:interval-ms 25})]
                     :handlers {:m (io/compose (io/recorder f) (io/matcher rules))}})]
    (try
      (t/send-keys! *server* pane-id "alpha" {:literal? true})
      (io/await w :m #(get-in % [1 :matches :a]) {:timeout-ms 3000})
      (t/send-keys! *server* pane-id " beta 7" {:literal? true})
      (io/await w :m #(get-in % [1 :matches :b]) {:timeout-ms 3000})
      (io/stop! w)
      (let [recorded (io/read-events f)]
        (is (seq recorded))
        (is (= (second (io/state w :m))
               (:state (io/replay (io/matcher rules) recorded)))))
      (finally (io/stop! w) (fs/delete-if-exists f)))))

(deftest handler-error-test
  (let [{:keys [pane-id]} (u/session!)
        errors (atom [])
        boom (io/handler nil (fn [_ _] (throw (ex-info "boom" {}))))
        w (io/watch *server* pane-id {:sources [(io/capture-source {:interval-ms 25})]
                                      :handlers {:boom boom :ok (io/matcher {:x "x"})}
                                      :on-error (fn [e _] (swap! errors conj (ex-message e)))})]
    (try
      (t/send-keys! *server* pane-id "x" {:literal? true})
      (io/await w :ok #(get-in % [:matches :x]) {:timeout-ms 3000})
      (is (= "boom" (first @errors)) "errors are reported and other handlers keep running")
      (finally (io/stop! w)))))

;;;; Strategies against tmux

(deftest keys-strategy-test
  (let [{:keys [pane-id]} (u/session!)]
    (is (= {:status :sent} (io/send! *server* pane-id "abc;" (io/keys))))
    (is (u/screen-contains? *server* pane-id "abc;"))
    (io/send! *server* pane-id "0123456789" (io/keys {:chunk-size 3 :delay-ms 10}))
    (is (u/screen-contains? *server* pane-id "abc;0123456789"))))

(defn- raw-reader!
  "A pane that reads `n` bytes in raw mode into a file, optionally after
  enabling bracketed paste. Returns [pane-id out-file]."
  [n bracketed?]
  (let [out (str (fs/create-temp-file))
        {:keys [pane-id]} (t/new-session! *server*
                                          {:shell (str (when bracketed? "printf '\\033[?2004h'; ")
                                                       "stty raw -echo; head -c " n " > " out "; cat")})]
    (Thread/sleep 300)
    [pane-id out]))

(deftest paste-strategy-test
  (testing "multiline and non-ASCII text arrives byte for byte, LF kept"
    (let [text (apply str (for [i (range 2000)] (str "line " i " ünï €; \"q\" $x `y`\n")))
          n (count (.getBytes ^String text "UTF-8"))
          [pane-id out] (raw-reader! n false)]
      (is (= {:status :sent} (io/send! *server* pane-id text (io/paste))))
      (is (u/eventually #(= text (slurp out)) 5000))
      (fs/delete out)))
  (testing "bracketed when the program enabled it"
    (let [[pane-id out] (raw-reader! 15 true)]
      (io/send! *server* pane-id "a\nb" (io/paste))
      (is (u/eventually #(= "\u001b[200~a\nb\u001b[201~" (slurp out)) 3000))
      (fs/delete out)))
  (testing "no buffers are left behind"
    (is (= [] (t/list-buffers *server*)))))

(deftest submit-strategy-test
  (let [{:keys [pane-id]} (t/new-session! *server* {:shell "read line; echo \"got:$line\"; cat"})
        visible? (fn [server pane text] (str/includes? (t/capture-pane server pane) text))]
    (Thread/sleep 200)
    (is (= {:status :submitted}
           (io/send! *server* pane-id "hello world" (io/submit (io/sanitize (io/paste)) {:verify visible?}))))
    (is (u/screen-contains? *server* pane-id "got:hello world")))
  (testing "a guard that refuses leaves the text unsubmitted"
    (let [{:keys [pane-id]} (t/new-session! *server* {:shell "read line; echo \"got:$line\"; cat"})]
      (Thread/sleep 200)
      (is (= {:status :sent-not-submitted :reason :guard}
             (io/send! *server* pane-id "held" (io/submit (io/paste) {:guard (constantly false)}))))
      (is (u/screen-contains? *server* pane-id "held"))
      (Thread/sleep 200)
      (is (not (str/includes? (t/capture-pane *server* pane-id) "got:")))))
  (testing "a failed paste is indeterminate and removes the buffer"
    (let [r (io/send! *server* "%999" "x" (io/submit (io/paste)))]
      (is (= :indeterminate (:status r)))
      (is (= [] (t/list-buffers *server*)))))
  (testing "a failed load is not-sent"
    (let [r (io/send! (u/new-server) "%0" "x" (io/submit (io/paste)))]
      (is (= :not-sent (:status r))))))
