(ns clj-tmux.scope-test
  (:require [babashka.fs :as fs]
            [clj-tmux.core :as t]
            [clj-tmux.control :as c]
            [clj-tmux.impl :as impl]
            [clj-tmux.impl.scope :as scope]
            [clj-tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing]]))

(defn- caught [f]
  (try (f) nil (catch Throwable e e)))

(defn- cleaned? [server]
  (not (fs/exists? (fs/parent (:socket-path server)))))

(deftest nested-servers-test
  (let [outer (t/with-temp-server [outer]
                (is (= "/dev/null" (:config outer)))
                (is (empty? (t/list-sessions outer)))
                (let [{:keys [session-id]} (t/new-session! outer {:cmd ["cat"]})
                      inner (t/with-temp-server [inner]
                              (is (not= (:socket-path inner) (:socket-path outer)))
                              (is (not= (:pid (t/server-info inner)) (:pid (t/server-info outer))))
                              (is (= session-id (:session-id (t/new-session! inner {:cmd ["cat"]}))))
                              inner)]
                  (is (cleaned? inner))
                  (is (t/has-session? outer session-id)))
                outer)]
    (is (cleaned? outer))))

(deftest config-test
  (let [file (fs/create-temp-file)]
    (try
      (spit (str file) "set -g @scope private\n")
      (is (= "private"
             (t/with-temp-server [srv {:config (str file)}]
               (t/new-session! srv {:cmd ["cat"]})
               (t/show-option srv "@scope" {:scope :global}))))
      (finally (fs/delete file))))
  (doseq [opts [{:socket-path "/tmp/unused"} {:socket-name "default"} {:control {}} {:config nil}]]
    (is (= :babashka.tmux.impl.scope/invalid-options
           (:type (ex-data (caught #(t/with-temp-server [_ opts] :unexpected))))))))

(deftest borrowed-server-test
  (u/with-server
    (fn []
      (let [{:keys [session-id pane-id]} (u/session!)
            conn (c/with-connection [client *server* {:session session-id}]
                   (is (= pane-id (t/query (c/server client) pane-id "#{pane_id}")))
                   client)]
        (is (not (c/open? conn)))
        (is (nil? (c/close! conn)))
        (is (= :done (c/with-connection [client *server*]
                       (c/close! client)
                       :done)))
        (is (empty? (t/list-clients *server*)))
        (is (t/has-session? *server* session-id))))))

(deftest exceptional-exit-test
  (let [original (ex-info "body failed" {})
        order (atom [])
        server (atom nil)
        failure (caught
                 #(t/with-temp-server [srv]
                    (reset! server srv)
                    (t/new-session! srv {:cmd ["cat"]})
                    (c/with-connection [conn srv]
                      (c/add-listener! conn :test
                                       (fn [{:keys [type]}]
                                         (when (= :exit type)
                                           (swap! order conj (t/server-running? srv)))))
                      (throw original))))]
    (is (identical? original failure))
    (is (= [true] @order) "the control client closed while the server was still running")
    (is (cleaned? @server))))

(deftest partial-setup-test
  (let [server (atom nil)
        original (ex-info "probe failed" {})]
    (testing "a failed startup probe releases its server and directory"
      (with-redefs [impl/run (fn [srv & _] (reset! server srv) (throw original))]
        (is (identical? original (caught #(t/with-temp-server [_] :unexpected)))))
      (is (cleaned? @server)))
    (testing "failed control attachment unwinds the outer scope"
      (let [failure (caught #(t/with-temp-server [srv]
                               (reset! server srv)
                               (t/new-session! srv {:cmd ["cat"]})
                               (c/with-connection [_ srv {:session "=missing"}] :unexpected)))]
        (is (= :babashka.tmux.control/attach-failed (:type (ex-data failure))))
        (is (cleaned? @server))))))

(deftest replacement-test
  (let [replacement (atom nil)]
    (try
      (t/with-temp-server [srv]
        (let [ids (t/new-session! srv {:cmd ["cat"]})]
          (t/kill-server! srv)
          (reset! replacement srv)
          (is (= ids (t/new-session! srv {:cmd ["cat"]})))))
      (is (t/server-running? @replacement))
      (is (= 1 (count (t/list-sessions @replacement))))
      (finally
        (when-let [srv @replacement]
          (t/kill-server! srv)
          (fs/delete-if-exists (fs/parent (:socket-path srv))))))))

(deftest unrelated-file-test
  (let [file (t/with-temp-server [srv]
               (let [p (fs/path (fs/parent (:socket-path srv)) "borrowed")]
                 (spit (str p) "keep")
                 p))]
    (try
      (is (= "keep" (slurp (str file))))
      (is (= [file] (vec (fs/list-dir (fs/parent file)))))
      (finally
        (fs/delete-if-exists file)
        (fs/delete-if-exists (fs/parent file))))))

(deftest cleanup-error-test
  (let [original (ex-info "original" {})
        cleanup (ex-info "cleanup" {})
        calls (atom 0)
        fail #(do (swap! calls inc) (throw cleanup))]
    (is (identical? original (caught #(scope/with-cleanup (fn [] (throw original)) fail))))
    (is (= [cleanup] (vec (.getSuppressed original))))
    (is (= 1 @calls))
    (is (identical? cleanup (caught #(scope/with-cleanup (constantly :ok) fail))))
    (is (= 2 @calls))))
