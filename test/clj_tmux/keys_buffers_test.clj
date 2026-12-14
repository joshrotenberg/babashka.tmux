(ns clj-tmux.keys-buffers-test
  (:require [babashka.fs :as fs]
            [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(deftest send-keys-test
  (let [{:keys [pane-id]} (u/session!)]
    (testing "key names"
      (t/send-keys! *server* pane-id ["echo" "Space" "keys" "Enter"])
      (is (u/screen-contains? *server* pane-id "echo keys")))
    (testing "literal text keeps key names as text"
      (t/send-keys! *server* pane-id "Enter C-c" {:literal? true})
      (is (u/screen-contains? *server* pane-id "Enter C-c")))
    (testing "hex"
      (t/send-keys! *server* pane-id ["0a" "68" "69"] {:hex? true})
      (is (u/screen-contains? *server* pane-id "\nhi")))
    (testing "repeat"
      (t/send-keys! *server* pane-id "Enter" {:repeat 1})
      (t/send-keys! *server* pane-id "z" {:literal? true :repeat 3})
      (is (u/screen-contains? *server* pane-id "zzz")))))

(deftest capture-test
  (let [{:keys [pane-id]} (t/new-session! *server* {:shell "printf '\\033[1mbold\\033[0m\\n'; seq 1 50; cat"
                                                    :width 80 :height 10})]
    (is (u/screen-contains? *server* pane-id "50"))
    (let [screen (t/capture-pane *server* pane-id)]
      (is (= 10 (count (re-seq #"\n" screen))) "one line per screen row")
      (is (str/starts-with? screen "42\n"))
      (is (not (str/includes? screen "bold"))))
    (testing "scrollback"
      (is (str/includes? (t/capture-pane *server* pane-id {:start "-"}) "bold"))
      (is (= "41" (str/trim (t/capture-pane *server* pane-id {:start -1 :end -1})))))
    (testing "escapes"
      (is (str/includes? (t/capture-pane *server* pane-id {:start "-" :escapes? true}) "\u001b[1mbold")))
    (testing "join wrapped lines"
      (let [{p :pane-id} (t/new-session! *server* {:shell (str "printf '" (apply str (repeat 100 "x")) "\\n'; cat")
                                                   :width 40 :height 10})]
        (is (u/screen-contains? *server* p "xxxx"))
        (is (str/includes? (t/capture-pane *server* p {:join? true}) (apply str (repeat 100 "x"))))
        (is (not (str/includes? (t/capture-pane *server* p) (apply str (repeat 41 "x")))))))))

(deftest buffers-test
  (let [{:keys [pane-id]} (u/session!)]
    (t/load-buffer! *server* "one\ntwo\n" {:name "b1"})
    (t/set-buffer! *server* "three" {:name "b2"})
    (t/set-buffer! *server* "+" {:name "b2" :append? true})
    (is (= "one\ntwo\n" (t/show-buffer *server* {:name "b1"})))
    (is (= "three+" (t/show-buffer *server* {:name "b2"})))
    (is (= #{"b1" "b2"} (set (map :name (t/list-buffers *server*)))))
    (is (= 8 (:size (first (filter #(= "b1" (:name %)) (t/list-buffers *server*))))))
    (let [f (fs/create-temp-file)]
      (t/save-buffer! *server* (str f) {:name "b1"})
      (is (= "one\ntwo\n" (slurp (str f))))
      (fs/delete f))
    (t/paste-buffer! *server* pane-id {:name "b1" :delete? true})
    (is (u/screen-contains? *server* pane-id "one\ntwo"))
    (is (= ["b2"] (map :name (t/list-buffers *server*))))
    (t/delete-buffer! *server* {:name "b2"})
    (is (= [] (t/list-buffers *server*)))))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest rename-buffer-test
  (let [{s :session-id} (u/session!)
        data (byte-array (map unchecked-byte (range 256)))
        dest "-quoted ' #{session_name} 雪 "
        file (fs/create-temp-file)]
    (try
      (c/with-connection [conn *server* {:session s}]
        (doseq [server [*server* (c/server conn)]]
          (testing "rename in place preserves binary data and literal names"
            (fs/write-bytes file data)
            (t/tmux! *server* "load-buffer" "-b" "src" (str file))
            (fs/write-bytes file (byte-array 0))
            (is (nil? (t/rename-buffer! server "src" ";")))
            (is (nil? (t/rename-buffer! server ";" dest)))
            (is (nil? (t/rename-buffer! server dest dest)))
            (is (= [{:name dest :size 256}] (t/list-buffers server {:fields [:name :size]})))
            (t/save-buffer! server (str file) {:name dest})
            (is (= (seq data) (seq (fs/read-all-bytes file))))
            (t/delete-buffer! server {:name dest}))
          (testing "only explicit replacement may discard an occupied buffer"
            (t/set-buffer! server "first" {:name "a"})
            (t/set-buffer! server "second" {:name "b"})
            (doseq [target ["missing" "b"]]
              (is (= {:type :babashka.tmux/buffer-not-found :name "missing"}
                     (failure #(t/rename-buffer! server "missing" target {:replace? true})))))
            (is (= {:type :babashka.tmux/buffer-exists :name "b"}
                   (failure #(t/rename-buffer! server "a" "b"))))
            (is (= "first" (t/show-buffer server {:name "a"})))
            (is (= "second" (t/show-buffer server {:name "b"})))
            (is (nil? (t/rename-buffer! server "a" "b" {:replace? true})))
            (is (= [{:name "b"}] (t/list-buffers server {:fields [:name]})))
            (is (= "first" (t/show-buffer server {:name "b"})))
            (t/delete-buffer! server {:name "b"}))))
      (finally (fs/delete file)))))

(deftest rename-buffer-validation
  (doseq [bad [nil "" (t/fmt "name") "a\u0000b"]]
    (is (= :babashka.tmux/invalid-argument (:type (failure #(t/rename-buffer! *server* bad "b")))))
    (is (= :babashka.tmux/invalid-argument (:type (failure #(t/rename-buffer! *server* "a" bad))))))
  (doseq [bad ["a\\b" "a\tb" "a\nb"]]
    (is (= :babashka.tmux/invalid-argument (:type (failure #(t/rename-buffer! *server* "a" bad))))))
  (with-redefs [t/list-commands (constantly [{:name "set-buffer" :usage "[-b name] data"}])]
    (is (= {:type :babashka.tmux/unsupported :command "set-buffer" :flag "-n"}
           (failure #(t/rename-buffer! *server* "a" "b"))))))

(deftest load-buffer-large-test
  (testing "large text goes over stdin byte for byte"
    (let [text (apply str (for [i (range 5000)] (str i " ünïcödé; \"q\" 'q' $HOME `x`\n")))]
      (u/session!)
      (t/load-buffer! *server* text {:name "big"})
      (is (= text (t/show-buffer *server* {:name "big"}))))))

(deftest bracketed-paste-test
  (testing "paste-buffer -p wraps the text when the program enabled bracketed paste"
    (let [out (str (fs/create-temp-file))
          {:keys [pane-id]} (t/new-session! *server*
                                            {:shell (str "printf '\\033[?2004h'; stty raw -echo; head -c 15 > " out "; cat")})]
      (Thread/sleep 300)
      (t/load-buffer! *server* "abc" {:name "p"})
      (t/paste-buffer! *server* pane-id {:name "p" :bracketed? true})
      (is (u/eventually #(= "\u001b[200~abc\u001b[201~" (slurp out))))
      (fs/delete out))))
