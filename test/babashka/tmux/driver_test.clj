(ns babashka.tmux.driver-test
  (:require [babashka.fs :as fs]
            [babashka.tmux :as t]
            [babashka.tmux.control :as c]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- both-transports [f]
  (let [ids (u/session! {:name "test" :window-name "base"})
        conn (c/connect *server* {:session (:session-id ids)})]
    (try
      (testing "subprocess" (f *server* ids))
      (testing "control mode" (f (c/server conn) ids))
      (finally (c/close! conn)))))

(deftest discovery-test
  (is (vector? (t/list-commands *server*)))
  (is (false? (t/server-running? *server*)))
  (is (nil? (t/session *server* "missing")))
  (is (nil? (t/window *server* "@0")))
  (both-transports
   (fn [srv _]
     (let [cmd (first (filter #(= "list-panes" (:name %)) (t/list-commands srv)))]
       (is (= "lsp" (:alias cmd)))
       (is (str/includes? (:usage cmd) "-F")))
     (is (t/supports-command? srv :list-panes))
     (is (t/supports-command? srv "lsp"))
     (is (t/supports-flag? srv "lsp" "-F"))
     (is (t/supports-flag? srv :capture-pane "-p"))
     (is (t/supports-flag? srv "wait-for" "-U"))
     (is (not (t/supports-flag? srv "capture-pane" "-z")))
     (is (false? (t/supports-command? srv "no-such-command"))))))

(deftest lookup-test
  (both-transports
   (fn [srv {:keys [session-id window-id pane-id]}]
     (is (= (first (t/list-sessions srv)) (t/session srv session-id)))
     (is (= {:name "test" :active window-id}
            (t/session srv (t/exact "test") {:fields [:name] :extra {:active "#{window_id}"}})))
     (is (= (first (t/list-windows srv {:target session-id})) (t/window srv window-id)))
     (is (= {:name "base"} (t/window srv "test:=base" {:fields [:name]})))
     (is (= window-id (:id (t/window srv (t/exact "base")))))
     (is (= {:window-id window-id} (t/pane srv pane-id {:fields [:window-id]})))
     (is (nil? (t/session srv (t/exact "tes"))))
     (is (nil? (t/window srv "@9999" {:fields [:active?]})))
     (is (nil? (t/pane srv "%9999")))
     (is (thrown? clojure.lang.ExceptionInfo (t/session srv "test" {:fields [:bogus]}))))))

(deftest navigation-test
  (both-transports
   (fn [srv {:keys [session-id window-id pane-id]}]
     (let [{other :window-id} (t/new-window! srv {:target session-id :cmd ["cat"]})
           {right :pane-id} (t/split-window! srv pane-id {:horizontal? true :cmd ["cat"]})]
       (try
         (is (= other (:id (t/window srv 1))))
         (t/next-window! srv session-id)
         (is (:active? (t/window srv other)))
         (t/previous-window! srv session-id)
         (is (:active? (t/window srv window-id)))
         (t/last-window! srv session-id)
         (is (:active? (t/window srv other)))
         (t/select-window! srv window-id)
         (t/select-pane! srv pane-id {:direction :right})
         (is (:active? (t/pane srv right)))
         (t/last-pane! srv window-id)
         (is (:active? (t/pane srv pane-id)))
         (t/select-layout! srv window-id :even-horizontal)
         (t/next-layout! srv window-id)
         (t/previous-layout! srv window-id)
         (is (pos? (:left (t/pane srv right))))
         (finally (t/kill-pane! srv right) (t/kill-window! srv other)))))))

(deftest switch-client-test
  (let [{a :session-id} (u/session! {:name "a"})
        {b :session-id} (u/session! {:name "b"})
        conn (c/connect *server* {:session a})
        srv (c/server conn)
        client (:name (first (t/list-clients *server* {:target a})))]
    (try
      (is (some? client))
      (t/switch-client! srv b)
      (is (= "b" (:session (first (t/list-clients *server*)))))
      (t/switch-client! *server* :last {:client client})
      (is (= "a" (:session (first (t/list-clients *server*)))))
      (is (nil? (t/refresh-client! srv {:status-only? true})))
      (finally (c/close! conn)))))

(deftest input-and-mode-test
  (both-transports
   (fn [srv {:keys [pane-id]}]
     (is (= "-p" (t/query srv pane-id "-p")))
     (t/set-buffer! srv "-p" {:name "dash"})
     (is (= "-p" (t/show-buffer srv {:name "dash"})))
     (is (= "-p" (t/tmux! srv "set-buffer" "-b" "dash" "--" "-p" ";"
                            "show-buffer" "-b" "dash")))
     (t/send-keys! srv pane-id "-X" {:literal? true})
     (is (u/screen-contains? srv pane-id "-X"))
     (t/set-option! srv "prefix" "z")
     (t/send-prefix! srv pane-id)
     (is (u/screen-contains? srv pane-id "-Xz"))
     (t/copy-mode! srv pane-id)
     (is (:in-mode? (t/pane srv pane-id)))
     (if (t/supports-flag? srv "capture-pane" "-M")
       (is (str/includes? (t/capture-pane srv pane-id {:mode? true}) "-Xz"))
       (is (thrown? clojure.lang.ExceptionInfo (t/capture-pane srv pane-id {:mode? true}))))
     (t/send-keys! srv pane-id "cancel" {:copy-mode? true})
     (is (false? (:in-mode? (t/pane srv pane-id))))
     (is (thrown-with-msg? clojure.lang.ExceptionInfo #"NUL"
                           (t/send-keys! srv pane-id "a\u0000b"))))))

(deftest leading-dash-test
  (let [dir (fs/create-temp-dir)
        program (fs/path (fs/create-dirs (fs/path dir "-Q")) "run")]
    (try
      ;; Use an executable directly. A shebang interpreter can interpret
      ;; a relative script path starting with a dash as its own option.
      (fs/create-sym-link program (fs/which "cat"))
      (spit (str (fs/path dir "-k")) "read the file\n")
      (both-transports
       (fn [srv {:keys [session-id]}]
         (testing "program names and their arguments are positional"
           (let [{:keys [pane-id]} (t/new-window! srv {:target session-id
                                                       :cwd (str dir)
                                                       :cmd ["-Q/run" "--" "-k" "-"]})]
             (is (u/screen-contains? srv pane-id "read the file"))))
         (testing "environment names cannot change tmux options"
           (t/set-environment! srv "-g" "-r" {:target session-id})
           (is (= "-r" (get (t/show-environment srv {:target session-id}) "-g")))
           (t/unset-environment! srv "-g" {:target session-id :remove? true})
           (is (nil? (get (t/show-environment srv {:target session-id}) "-g" :missing)))
           (t/unset-environment! srv "-g" {:target session-id})
           (is (not (contains? (t/show-environment srv {:target session-id}) "-g"))))))
      (finally (fs/delete-tree dir)))))

(deftest nul-argv-test
  (let [bad "bad\u0000arg"
        invalid? (fn [f]
                   (try (f) false
                        (catch clojure.lang.ExceptionInfo e
                          (= :babashka.tmux/invalid-argument (:type (ex-data e))))))]
    (testing "global options and attach targets"
      (is (invalid? #(t/list-sessions (assoc *server* :config bad))))
      (is (invalid? #(c/connect *server* {:session bad})))
      (is (invalid? #(t/attach! *server* bad))))
    (both-transports
     (fn [srv _]
       (let [args ["set-option" "-g" "@before" "ran" ";" "set-buffer" bad]]
         (is (invalid? #(apply t/tmux! srv args)))
         (when-let [conn (:control srv)]
           (is (invalid? #(c/command! conn args))))
         (is (nil? (t/show-option srv "@before" {:scope :global}))))))))

(deftest wait-and-timeout-test
  (both-transports
   (fn [srv {:keys [pane-id]}]
     (let [srv (assoc srv :timeout-ms 3000)
           channel (str (random-uuid))
           waiter (future (t/wait-for! srv channel) :woke)]
       (try
         (is (= :waiting (deref waiter 100 :waiting)))
         (is (= pane-id (t/query srv pane-id "#{pane_id}")))
         (t/wait-for! srv channel {:signal? true})
         (is (= :woke (deref waiter 3000 :timeout)))
         (finally (when-not (realized? waiter)
                    (t/wait-for! *server* channel {:signal? true})))))
     (let [e (try (t/wait-for! srv "unsignalled" {:timeout-ms 100})
                  (catch clojure.lang.ExceptionInfo e e))]
       (is (= :babashka.tmux/timeout (:type (ex-data e))))
       (is (= 100 (:timeout-ms (ex-data e)))))
     (is (thrown? clojure.lang.ExceptionInfo (t/tmux! srv {:timeout-ms -1} "kill-server")))
     (is (= pane-id (t/query srv pane-id "#{pane_id}"))))))

(deftest config-and-bindings-test
  (both-transports
   (fn [srv _]
     (let [path (fs/create-temp-file {:suffix ".conf"})
           config "set-option -g @driver 'from stdin'\n"]
       (try
         (spit (str path) "set-option -g @driver file\n")
         (t/source-file! srv path)
         (is (= "file" (t/show-option srv "@driver" {:scope :global})))
         (t/source-string! srv config {:parse-only? true})
         (is (= "file" (t/show-option srv "@driver" {:scope :global})))
         (t/source-string! srv config)
         (is (= "from stdin" (t/show-option srv "@driver" {:scope :global})))
         (finally (fs/delete path))))
     (let [opts {:table "bb-driver"}
           bindings #(filter (fn [s] (str/includes? s "bb-driver")) (t/list-keys srv))]
       (t/bind-key! srv "x" ["display-message" "-p" "two words"] (assoc opts :repeat? true))
       (t/bind-key! srv "y" "next-window" opts)
       (is (= 2 (count (bindings))))
       (is (some #(str/includes? % "two words") (bindings)))
       (t/unbind-key! srv "x" opts)
       (t/unbind-key! srv "y" opts)
       (is (empty? (bindings)))))))

(deftest format-records-test
  (both-transports
   (fn [srv {:keys [pane-id window-id]}]
     (let [other (:pane-id (t/split-window! srv pane-id {:cmd ["cat"]}))
           opts {:fields [:id] :extra (array-map :value "#{@sample}" :after "#{pane_id}")}]
       (try
         (doseq [value ["one\ntwo" "one|~bbtmux~|two" "  ü\n\n✓\n" "\n" "  " ""]]
           (t/set-option! srv "@sample" value {:scope :global})
           (let [rows (t/list-panes srv (assoc opts :target window-id))
                 expected (when (seq value) value)]
             (is (= 2 (count rows)))
             (is (= #{pane-id other} (set (map :id rows))))
             (is (every? #(= {:id (:id %) :value expected :after (:id %)} %) rows))
             (is (= {:value expected} (t/pane srv pane-id {:fields [] :extra {:value "#{@sample}"}})))))
         (is (= [{} {}] (t/list-panes srv {:target window-id :fields []})))
         (finally (t/kill-pane! srv other)))))))

(deftest carriage-return-test
  (let [{:keys [pane-id session-id]} (u/session!)
        opts {:fields [:id] :extra {:value "#{@sample}"}}]
    (c/with-connection [conn *server* {:session session-id}]
      (let [srv (c/server conn)]
        (doseq [value ["one\rtwo" "one\r\ntwo" "雪\r\n\nend\r"]]
          (t/set-option! *server* "@sample" value {:scope :global})
          ;; tmux 3.5a renders CR as the two characters \r in formats.
          (let [expected (t/pane *server* pane-id opts)]
            (is (some? (:value expected)))
            (is (= expected (t/pane srv pane-id opts)))
            (is (= [expected] (t/list-panes srv opts)))))))))

(deftest multiline-directory-test
  (let [parent (fs/create-temp-dir)
        dir (str (fs/canonicalize (fs/create-dirs (fs/path parent "first\nsecond|~bbtmux~|"))))]
    (try
      (both-transports
       (fn [srv {:keys [session-id]}]
         (let [{:keys [pane-id window-id]} (t/new-window! srv {:target session-id :cwd dir :cmd ["cat"]})]
           (try
             (is (u/eventually #(= dir (:current-path (t/pane srv pane-id)))))
             (is (= [{:id pane-id :current-path dir}]
                    (t/list-panes srv {:target window-id :fields [:id :current-path]})))
             (finally (t/kill-window! srv window-id))))))
      (finally (fs/delete-tree parent)))))

(deftest literal-names-test
  (both-transports
   (fn [srv {:keys [session-id pane-id window-id]}]
     (let [value "-it's #{} #{pid} ## ü;"]
       (t/rename-session! srv session-id value)
       (t/rename-window! srv window-id value)
       (t/set-pane-title! srv pane-id value)
       (is (= value (:name (t/session srv session-id))))
       (is (= value (:name (t/window srv window-id))))
       (is (= value (:title (t/pane srv pane-id))))
       (t/rename-session! srv session-id "test")
       (let [{new-session :session-id first-window :window-id}
             (t/new-session! srv {:name value :window-name value :cmd ["cat"]})]
         (try
           (is (= value (:name (t/session srv new-session))))
           (is (= value (:name (t/window srv first-window))))
           (let [{w :window-id p :pane-id} (t/new-window! srv {:target new-session :name value :cmd ["cat"]})
                 {other :pane-id} (t/split-window! srv p {:cmd ["cat"]})
                 {broken :window-id} (t/break-pane! srv other {:name value :detached? true})]
             (is (= value (:name (t/window srv w))))
             (is (= value (:name (t/window srv broken)))))
           (finally (t/kill-session! srv new-session))))))))

(deftest literal-files-test
  (let [dir (fs/create-temp-dir)
        file (fs/path dir "it's #{pid} ##;")]
    (try
      (both-transports
       (fn [srv _]
         (let [opts {:name "buf#{pid}"}]
           (t/set-buffer! srv "set -g @loaded ok\n" opts)
           (is (= "buf#{pid}" (:name (first (t/list-buffers srv)))))
           (t/save-buffer! srv file opts)
           (is (fs/exists? file))
           (when (fs/exists? file)
             (t/source-file! srv file)
             (is (= "ok" (t/show-option srv "@loaded" {:scope :global})))
             (t/unset-option! srv "@loaded" {:scope :global})
             (fs/delete file)))))
      (finally (fs/delete-tree dir)))))

(deftest explicit-format-test
  (is (thrown? clojure.lang.ExceptionInfo (t/fmt nil)))
  (both-transports
   (fn [srv {:keys [session-id pane-id window-id]}]
     (let [pid (t/query srv pane-id "#{pid}")
           expression (t/fmt "name-#{pid}")
           expanded (str "name-" pid)
           parent (fs/create-temp-dir)
           dir (str (fs/canonicalize (fs/create-dirs (fs/path parent pid))))]
       (try
         (t/rename-session! srv session-id expression)
         (t/rename-window! srv window-id expression)
         (t/set-pane-title! srv pane-id expression)
         (is (= expanded (:name (t/session srv session-id))))
         (is (= expanded (:name (t/window srv window-id))))
         (is (= expanded (:title (t/pane srv pane-id))))
         (t/rename-session! srv session-id "test")
         (let [{other :session-id first-window :window-id}
               (t/new-session! srv {:name expression :window-name expression :cmd ["cat"]})]
           (try
             (is (= expanded (:name (t/session srv other))))
             (is (= expanded (:name (t/window srv first-window))))
             (let [{w :window-id p :pane-id}
                   (t/new-window! srv {:target other :name expression :cmd ["cat"]
                                       :cwd (t/fmt (str parent "/#{pid}"))})]
               (is (= expanded (:name (t/window srv w))))
               (is (u/eventually #(= dir (:current-path (t/pane srv p))))))
             (finally (t/kill-session! srv other))))
         (t/set-buffer! srv "saved" {:name "fmt"})
         (t/save-buffer! srv (t/fmt (str parent "/saved-#{pid}")) {:name "fmt"})
         (is (= "saved" (slurp (str parent "/saved-" pid))))
         (is (= (str pid "\n") (t/tmux! srv "display-message" "-p" "#{pid}")))
         (finally (fs/delete-tree parent)))))))

(deftest source-file-replies-test
  (let [file (fs/create-temp-file {:suffix ".conf"})]
    (try
      (spit (str file) "display-message -p first\ndisplay-message -p second\n")
      (both-transports
       (fn [srv {:keys [pane-id]}]
         (is (= "first\nsecond\n" (t/source-file! srv file)))
         (is (= pane-id (t/query srv pane-id "#{pane_id}")))
         (when-let [conn (:control srv)]
           (is (= "first\nsecond\n" (c/command! conn ["source" (str file)])))
           (is (= pane-id (t/query srv pane-id "#{pane_id}"))))))
      (finally (fs/delete file)))))
