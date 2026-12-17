(ns clj-tmux.compat-test
  (:require [babashka.tmux :as old]
            [babashka.tmux.control :as old-control]
            [babashka.tmux.io :as old-io]
            [babashka.tmux.lifecycle :as old-life]
            [clj-tmux.control :as control]
            [clj-tmux.core :as tmux]
            [clj-tmux.io :as io]
            [clj-tmux.lifecycle :as life]
            [clojure.test :refer [deftest is testing]]))

(deftest public-api
  (doseq [[legacy current] [['babashka.tmux 'clj-tmux.core]
                            ['babashka.tmux.control 'clj-tmux.control]
                            ['babashka.tmux.io 'clj-tmux.io]
                            ['babashka.tmux.lifecycle 'clj-tmux.lifecycle]]]
    (testing (str legacy)
      (let [before (ns-publics legacy)
            after (ns-publics current)]
        (is (= (set (keys before)) (set (keys after))))
        (doseq [[sym v] before]
          (testing (str sym)
            (let [target (get after sym)
                  metadata #(select-keys (meta %) [:arglists :doc :macro])]
              (is (= (metadata v) (metadata target)))
              (when-not (:macro (meta v))
                (is (identical? @v @target))))))))))

(deftest shared-resources
  (old/with-temp-server [srv]
    (let [{:keys [session-id pane-id]} (tmux/new-session! srv {:cmd ["cat"]})
          conn (old-control/with-connection [client srv {:session session-id}]
                 (let [attached (control/server client)
                       watcher (old-life/watch client)]
                   (try
                     (is (contains? (:panes (life/state watcher)) pane-id))
                     (is (= pane-id (old/query attached pane-id "#{pane_id}")))
                     (is (= :sent (:status (io/send! attached pane-id "hello" (old-io/keys)))))
                     (finally (life/stop! watcher))))
                 client)]
      (is (not (control/open? conn)))
      (is (= :clj-tmux.control/closed
             (try (control/command! conn ["list-sessions"])
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      (is (= :clj-tmux.core/invalid-argument
             (try (tmux/tmux! srv "set-buffer" "a\u0000b")
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))
