;; Run from test/consumer so only the dependency supplies the library.
(require '[babashka.tmux :as tmux]
         '[babashka.tmux.control :as control]
         '[babashka.tmux.io :as pane-io])

(let [server {:socket-name (str "bbtmux-test-" (random-uuid))}]
  (try
    (let [{:keys [session-id pane-id]} (tmux/new-session! server {:cmd ["cat"]})
          conn (control/connect server {:session session-id})]
      (try
        (let [attached (control/server conn)]
          (assert (= pane-id (tmux/query attached pane-id "#{pane_id}")))
          (assert (= :sent (:status (pane-io/send! attached pane-id "hello" (pane-io/keys))))))
        (finally (control/close! conn)))
      ;; Callers can dispatch on the literal keyword even if aliases change.
      (assert (= :babashka.tmux.control/closed
                 (try (control/command! conn ["list-sessions"])
                      (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (finally
      (tmux/kill-server! server)
      (shutdown-agents))))

(println "Consumer smoke test passed")
