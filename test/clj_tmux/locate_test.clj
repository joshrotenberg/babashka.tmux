(ns clj-tmux.locate-test
  (:require [babashka.fs :as fs]
            [clj-tmux.core :as t]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- launch-env [{:keys [session-id pane-id]}]
  (let [{:keys [pid socket-path]} (t/server-info *server*)]
    {"TMUX" (str socket-path "," pid "," (subs session-id 1))
     "TMUX_PANE" pane-id}))

(defn- error-data [env]
  (try (t/locate env) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest invalid-environment-test
  (with-redefs [t/server-info (fn [_] (throw (AssertionError. "Unexpected server lookup")))]
    (let [env {"TMUX" "/tmp/unused,123,0" "TMUX_PANE" "%0" "OTHER" "private"}]
      (doseq [k ["TMUX" "TMUX_PANE"]]
        (is (= {:type :clj-tmux.core/missing-env :variable k} (error-data (dissoc env k)))))
      (doseq [[k values] {"TMUX" ["" "default" ",123,0" "/s,0,1" "/s,1," "/s,abc,0" "/s,9,2x"
                                  "/s,999999999999999999999,0" "/s,1,2147483648" "/s\u0000x,2,3" 8]
                          "TMUX_PANE" ["" "0" "%" "%-1" "%1.0" "%0 " "%1\n" "%00" "%4294967296" false]}
              value values]
        (is (= {:type :clj-tmux.core/invalid-env :variable k} (error-data (assoc env k value))))))))

(deftest process-environment-test
  (testing "a process running inside a real pane on a socket with commas"
    (let [dir (fs/create-temp-dir {:dir "/tmp" :prefix "bbt"})
          srv {:socket-path (str (fs/path dir "one,2,three"))}
          cli (if (System/getProperty "babashka.version")
                ["bb" "-cp" "src"]
                ["java" "-cp" (System/getProperty "java.class.path") "clojure.main"])
          expr "(require '[clj-tmux.core :as t])
                (let [{:keys [pane-id session-id window-id server]} (t/locate)]
                  (println \"located\" pane-id session-id window-id (t/query server pane-id \"#{pane_id}\"))
                  (flush)
                  (read-line))"]
      (try
        (let [{:keys [pane-id session-id window-id]}
              (t/new-session! srv {:cwd (str (fs/canonicalize ".")) :cmd (into cli ["-e" expr])})
              expected (str "located " pane-id " " session-id " " window-id " " pane-id)]
          (is (u/eventually #(.contains ^String (t/capture-pane srv pane-id) expected) 15000)))
        (finally
          (t/kill-server! srv)
          (fs/delete-tree dir))))))

(deftest live-membership-test
  (let [{a :session-id p :pane-id} (u/session!)
        {b :session-id} (u/session!)
        {w :window-id q :pane-id :as ids} (t/split-window! *server* p {:cmd ["cat"]})
        env (launch-env ids)]
    (testing "a non-active pane is resolved directly"
      (let [here (t/locate env)]
        (is (= q (:pane-id here)))
        (is (false? (:pane-active? here)))
        (is (false? (:dead? here)))
        (is (= (t/server-info *server*) (:server here)))
        (is (= q (t/query (:server here) q "#{pane_id}")))
        (is (= a (:launch-session-id here) (:session-id here)))))
    (testing "move the window, leaving its launch session behind"
      (t/new-window! *server* {:target a :cmd ["cat"]})
      (t/move-window! *server* w (str b ":3"))
      (let [here (t/locate env)]
        (is (= a (:launch-session-id here)))
        (is (= b (:session-id here)))
        (is (= w (:window-id here)))
        (is (= #{[b 3]} (set (keys (:links here)))))))
    (testing "two links in one session still identify a single session"
      (t/link-window! *server* w (str b ":7"))
      (let [here (t/locate env)]
        (is (= b (:session-id here)))
        (is (false? (get-in here [:links [b 3] :active?])))
        (is (true? (get-in here [:links [b 7] :active?])))))
    (testing "a shared window has no unique client view"
      (t/link-window! *server* w (str a ":5"))
      (let [here (t/locate env)]
        (is (nil? (:session-id here)))
        (is (= #{[a 5] [b 3] [b 7]} (set (keys (:links here)))))))
    (testing "moving the pane changes its live window"
      (let [{target :pane-id other :window-id} (t/new-window! *server* {:target b :cmd ["cat"]})]
        (t/move-pane! *server* q target)
        (is (= other (:window-id (t/locate env))))
        (is (= b (:session-id (t/locate env))))))
    (testing "a retained dead pane still has a location"
      (t/set-option! *server* "remain-on-exit" "on" {:scope :pane :target q})
      (t/respawn-pane! *server* q {:kill? true :cmd ["sh" "-c" "exit 3"]})
      (is (u/eventually #(:dead? (t/pane *server* q))))
      (is (true? (:dead? (t/locate env)))))
    (testing "a vanished pane never resolves to another pane"
      (t/kill-pane! *server* q)
      (is (= {:type :clj-tmux.core/pane-not-found :pane-id q} (error-data env))))))

(deftest restart-test
  (let [ids (u/session!)
        env (launch-env ids)]
    (t/kill-server! *server*)
    (is (= :clj-tmux.core/no-server (:type (error-data env))))
    (is (false? (t/server-running? *server*)))
    (let [replacement (u/session!)]
      (is (= (:pane-id ids) (:pane-id replacement)))
      (with-redefs [t/list-sessions (fn [_] (throw (AssertionError. "Read replacement sessions")))]
        (is (= :clj-tmux.core/server-changed (:type (error-data env)))))
      (is (= (:pane-id replacement) (:pane-id (t/locate (launch-env replacement))))))))
