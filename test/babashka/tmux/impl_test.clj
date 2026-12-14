(ns babashka.tmux.impl-test
  (:require [babashka.tmux.impl :as impl]
            [clojure.test :refer [deftest is testing]]))

(deftest escape-arg-test
  (is (= "abc" (impl/escape-arg "abc")))
  (is (= "a;b" (impl/escape-arg "a;b")) "only a trailing ; is special")
  (is (= "SELECT 1\\;" (impl/escape-arg "SELECT 1;")))
  (is (= "\\;" (impl/escape-arg ";")))
  (testing "one backslash is added before a trailing ; that follows backslashes"
    ;; a\; becomes a\\;
    (is (= (str "a" "\\\\" ";") (impl/escape-arg (str "a" "\\" ";"))))))

(deftest escape-start-dir-test
  (is (= "/tmp/a##b" (impl/escape-start-dir "/tmp/a#b"))))

(deftest shell-quote-test
  (is (= "'abc'" (impl/shell-quote "abc")))
  (is (= "'it'\\''s'" (impl/shell-quote "it's"))))

(deftest command-args-test
  (is (= [] (impl/command-args {})))
  (is (= ["'vim'"] (impl/command-args {:cmd ["vim"]})) "one item is quoted for sh -c")
  (is (= ["'/a b/prog'"] (impl/command-args {:cmd ["/a b/prog"]})))
  (is (= ["vim" "x"] (impl/command-args {:cmd ["vim" "x"]})))
  (is (= ["echo hi && sleep 1"] (impl/command-args {:shell "echo hi && sleep 1"})))
  (is (thrown? clojure.lang.ExceptionInfo (impl/command-args {:cmd ["a"] :shell "b"})))
  (is (thrown? clojure.lang.ExceptionInfo (impl/command-args {:cmd "vim"}))))

(deftest env-args-test
  (is (= ["-e" "A=1" "-e" "B=x y"] (impl/env-args (array-map "A" 1 :B "x y")))))

(deftest server-args-test
  (is (= [] (impl/server-args {})) "the default server gets no socket or config")
  (is (= ["-L" "x" "-f" "/dev/null"] (impl/server-args {:socket-name "x"})))
  (is (= ["-S" "/tmp/s" "-f" "/dev/null"] (impl/server-args {:socket-path "/tmp/s"})))
  (is (= ["-L" "x"] (impl/server-args {:socket-name "x" :config nil})))
  (is (= ["-L" "x" "-f" "/etc/t.conf"] (impl/server-args {:socket-name "x" :config "/etc/t.conf"})))
  (is (= ["-f" "/c"] (impl/server-args {:config "/c"})))
  (is (thrown? clojure.lang.ExceptionInfo (impl/server-args {:socket-name "x" :socket-path "/y"}))))

(deftest base-argv-test
  (is (= ["tmux" "-u"] (impl/base-argv {})))
  (is (= ["/opt/tmux" "-u" "-L" "x" "-f" "/dev/null"] (impl/base-argv {:tmux "/opt/tmux" :socket-name "x"}))))

(deftest no-server-error-test
  (is (impl/no-server-error? "no server running on /tmp/tmux-501/x\n"))
  (is (impl/no-server-error? "error connecting to /tmp/tmux-501/x (No such file or directory)\n"))
  (is (impl/no-server-error? "error connecting to /tmp/tmux-501/x (Connection refused)\n"))
  (is (not (impl/no-server-error? "error connecting to /tmp/tmux-501/x (Permission denied)\n")))
  (is (not (impl/no-server-error? "can't find session: no server running on \n"))
      "the phrase must start the line")
  (is (not (impl/no-server-error? "can't find pane: %9\n"))))

(deftest check-socket-path-test
  (is (nil? (impl/check-socket-path! {:socket-path "/tmp/short"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"longer than"
                        (impl/check-socket-path! {:socket-path (apply str "/tmp/" (repeat 120 "a"))})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"longer than"
                        (impl/check-socket-path! {:socket-name (apply str (repeat 120 "a"))}))))

(deftest parse-lines-test
  (let [fields [[:id "#{pane_id}" :str] [:width "#{pane_width}" :int]
                [:dead? "#{pane_dead}" :bool] [:status "#{pane_dead_status}" :int]]
        sep impl/separator]
    (is (= "#{pane_id}|~bbtmux~|#{pane_width}|~bbtmux~|#{pane_dead}|~bbtmux~|#{pane_dead_status}"
           (impl/format-string fields)))
    (is (= [{:id "%1" :width 80 :dead? false :status nil}
            {:id "%2" :width 40 :dead? true :status 3}]
           (impl/parse-lines fields (str "%1" sep "80" sep "0" sep "\n"
                                         "%2" sep "40" sep "1" sep "3\n"))))
    (is (= [] (impl/parse-lines fields "")))))

(deftest select-fields-test
  (let [spec [[:a "#{a}" :str] [:b "#{b}" :int]]]
    (is (= spec (impl/select-fields spec nil nil)))
    (is (= [[:b "#{b}" :int]] (impl/select-fields spec [:b] nil)))
    (is (= [[:a "#{a}" :str] [:x "#{@x}" :str]] (impl/select-fields spec [:a] {:x "#{@x}"})))
    (is (thrown? clojure.lang.ExceptionInfo (impl/select-fields spec [:nope] nil)))))

(deftest parse-options-test
  (is (= {"@empty" "" "@q" "a \"b\" c" "default-size" "80x24" "status-format[0]" "x y" "unset" nil}
         (impl/parse-options (str "default-size 80x24\n"
                                  "@q \"a \\\"b\\\" c\"\n"
                                  "@empty ''\n"
                                  "status-format[0] \"x y\"\n"
                                  "unset\n")))))

(deftest unquote-value-test
  (is (= "a\tb\nc\rd\u0001e\u001bf\\g\"h$i#j ü~k"
         (impl/unquote-value "\"a\\tb\\nc\\rd\\001e\\033f\\\\g\\\"h\\$i#j ü~k\""))))

(deftest parse-environment-test
  (is (= {"A" "1" "B" "x=y" "GONE" nil}
         (impl/parse-environment "A=1\nB=x=y\n-GONE\n"))))
