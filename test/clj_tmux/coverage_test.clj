(ns clj-tmux.coverage-test
  (:require [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- inventory []
  (for [line (str/split-lines (slurp "doc/command-inventory.md"))
        :when (str/starts-with? line "| `")
        :let [[_ command wrappers flags]
              (re-matches #"\| `([a-z-]+)` \| ([^|]+) \| (?:`([a-zA-Z0-9]+)`|none) \|" line)]]
    (do
      (is command (str "Malformed command row " line))
      [command {:functions (when-not (= wrappers "raw")
                             (map second (re-seq #"`([^`]+)`" (or wrappers ""))))
                :flags flags}])))

(deftest command-inventory
  (let [rows (inventory)
        commands (into {} rows)
        public (into (set (map str (keys (ns-publics 'clj-tmux.core))))
                     (map #(str "control/" %) (keys (ns-publics 'clj-tmux.control))))]
    (is (= (count rows) (count commands)) "command names are unique")
    (is (= 75 (count (filter :functions (vals commands)))))
    (is (empty? (remove public (mapcat :functions (vals commands)))))
    (t/with-temp-server [srv]
      (let [{s :session-id} (t/new-session! srv {:cmd ["cat"]})
            version (:version (t/server-info srv))
            advertised (t/list-commands srv)
            actual (set (map :name advertised))
            expected (set (keys commands))]
        (c/with-connection [conn srv {:session s}]
          (is (= advertised (t/list-commands (c/server conn)))))
        (testing "reference releases have no unclassified or missing commands"
          (when-let [absent ({"3.5a" #{"new-pane" "switch-mode"}
                              "3.7c" #{"switch-mode"}
                              "3.8" #{}} version)]
            (is (= absent (set/difference expected actual)))
            (is (empty? (set/difference actual expected)))))
        ;; Use one real command listing for all the flag checks.
        (with-redefs [t/list-commands (constantly advertised)]
          (doseq [[command {:keys [functions flags]}] commands
                  :when (and functions (not (and (= command "new-pane") (= version "3.5a"))))]
            (is (contains? actual command) command)
            (doseq [letter flags]
              (let [flag (str "-" letter)
                    absent-on ({["capture-pane" "-M"] #{"3.5a"}
                                ["display-message" "-C"] #{"3.5a"}
                                ["run-shell" "-E"] #{"3.5a"}
                                ["new-pane" "-d"] #{"3.8"}
                                ["move-pane" "-X"] #{"3.5a" "3.7c"}
                                ["move-pane" "-Y"] #{"3.5a" "3.7c"}
                                ["display-panes" "-b"] #{"3.8"}} [command flag])
                    supported? (t/supports-flag? srv command flag)]
                (when (or (nil? absent-on) (#{"3.5a" "3.7c" "3.8"} version))
                  (is (= (not (contains? absent-on version)) supported?)
                      (str command " " flag)))))))))))
