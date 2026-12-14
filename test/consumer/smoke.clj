;; Run from test/consumer so only the dependency supplies the library.
(require '[clj-tmux.core :as tmux]
         '[clj-tmux.control :as control]
         '[clj-tmux.io :as pane-io]
         '[clj-tmux.lifecycle :as life]
         '[babashka.tmux :as old]
         '[babashka.tmux.control :as old-control]
         '[babashka.tmux.io :as old-io]
         '[babashka.tmux.lifecycle :as old-life])

(let [server {:socket-name (str "bbtmux-test-" (random-uuid))}]
  (try
    (let [{:keys [session-id pane-id]} (tmux/new-session! server {:cmd ["cat"]})
          conn (control/connect server {:session session-id})]
      (try
        (let [attached (control/server conn)]
          (assert (= pane-id (tmux/query attached pane-id "#{pane_id}")))
          (assert (= pane-id (old/query (old-control/server conn) pane-id "#{pane_id}")))
          (assert (= :sent (:status (pane-io/send! attached pane-id "hello" (old-io/keys)))))
          (let [watcher (life/watch conn)]
            (try
              (assert (contains? (:panes (old-life/state watcher)) pane-id))
              (finally (life/stop! watcher)))))
        (finally (control/close! conn)))
      ;; Callers can dispatch on the literal keyword even if aliases change.
      (assert (= :babashka.tmux.control/closed
                 (try (control/command! conn ["list-sessions"])
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (finally
      (tmux/kill-server! server)
      (shutdown-agents))))

(println "Consumer smoke test passed")
