(ns babashka.tmux.pane-test
  (:require [babashka.fs :as fs]
            [babashka.tmux :as t]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- panes [window-id]
  (t/list-panes *server* {:target window-id}))

(deftest split-test
  (let [{:keys [window-id pane-id]} (u/session!)
        below (t/split-window! *server* pane-id {:cmd ["cat"]})
        beside (t/split-window! *server* pane-id {:horizontal? true :size 20 :cmd ["cat"]})]
    (is (= window-id (:window-id below)))
    (is (= 3 (count (panes window-id))))
    (is (= pane-id (:id (first (filter :active? (panes window-id)))))
        "new panes do not take focus by default")
    (let [p (t/pane *server* (:pane-id beside))]
      (is (= 20 (:width p)))
      (is (= "cat" (:current-command p))))
    (testing "the new pane is below or beside"
      (let [orig (t/pane *server* pane-id)]
        (is (> (:top (t/pane *server* (:pane-id below))) (:top orig)))
        (is (> (:left (t/pane *server* (:pane-id beside))) (:left orig)))))
    (testing ":before? and :select?"
      (let [{new-id :pane-id} (t/split-window! *server* pane-id {:before? true :select? true :cmd ["cat"]})]
        (is (< (:top (t/pane *server* new-id)) (:top (t/pane *server* pane-id))))
        (is (:active? (t/pane *server* new-id)))))))

(deftest pane-test
  (let [{:keys [pane-id window-id session-id]} (u/session!)]
    (is (= {:id pane-id :window-id window-id :session-id session-id :width 80 :height 24}
           (select-keys (t/pane *server* pane-id) [:id :window-id :session-id :width :height])))
    (is (= {:width 80} (t/pane *server* pane-id {:fields [:width]})))
    (is (nil? (t/pane *server* "%999")))
    (is (= 1 (count (t/list-panes *server* {:all? true}))))
    (is (= 1 (count (t/list-panes *server* {:target session-id :session? true}))))))

(deftest select-and-title-test
  (let [{:keys [pane-id]} (u/session!)
        {other :pane-id} (t/split-window! *server* pane-id {:cmd ["cat"]})]
    (t/select-pane! *server* other)
    (is (:active? (t/pane *server* other)))
    (is (not (:active? (t/pane *server* pane-id))))
    (t/set-pane-title! *server* pane-id "worker")
    (is (= "worker" (:title (t/pane *server* pane-id))))
    (testing "disabled input discards keys"
      (t/set-pane-input! *server* pane-id false)
      (t/send-keys! *server* pane-id "lost" {:literal? true})
      (t/set-pane-input! *server* pane-id true)
      (t/send-keys! *server* pane-id "kept" {:literal? true})
      (is (u/screen-contains? *server* pane-id "kept"))
      (is (not (str/includes? (t/capture-pane *server* pane-id) "lost"))))))

(deftest kill-test
  (let [{:keys [window-id pane-id]} (u/session!)
        {a :pane-id} (t/split-window! *server* pane-id {:cmd ["cat"]})
        _ (t/split-window! *server* pane-id {:cmd ["cat"]})]
    (t/kill-pane! *server* a)
    (is (= 2 (count (panes window-id))))
    (t/kill-pane! *server* pane-id {:others? true})
    (is (= [pane-id] (map :id (panes window-id))))))

(deftest swap-join-break-test
  (let [{:keys [window-id pane-id]} (u/session!)
        {b :pane-id} (t/split-window! *server* pane-id {:cmd ["cat"]})]
    (t/swap-pane! *server* pane-id b)
    (is (= [b pane-id] (map :id (panes window-id))))
    (let [{new-window :window-id new-pane :pane-id} (t/break-pane! *server* b {:name "broken" :detached? true})]
      (is (= b new-pane))
      (is (not= window-id new-window))
      (is (= "broken" (:name (first (filter #(= new-window (:id %)) (t/list-windows *server* {:all? true}))))))
      (t/join-pane! *server* b pane-id {:horizontal? true :detached? true})
      (is (= #{pane-id b} (set (map :id (panes window-id)))))
      (t/move-pane! *server* b pane-id {:before? true})
      ;; tmux 3.7c keeps the pane indexes when moving within a window.
      (is (< (:top (t/pane *server* b)) (:top (t/pane *server* pane-id)))))))

(deftest resize-and-zoom-test
  (let [{:keys [pane-id window-id]} (u/session!)
        _ (t/split-window! *server* pane-id {:cmd ["cat"]})
        h (:height (t/pane *server* pane-id))]
    (t/resize-pane! *server* pane-id {:down 3})
    (is (= (+ h 3) (:height (t/pane *server* pane-id))))
    (t/resize-pane! *server* pane-id {:height 5})
    (is (= 5 (:height (t/pane *server* pane-id))))
    (t/resize-pane! *server* pane-id {:zoom? true})
    (is (:zoomed? (first (t/list-windows *server* {:all? true}))))
    (is (= window-id (:id (first (t/list-windows *server* {:all? true})))))))

(deftest respawn-and-dead-test
  (let [{:keys [pane-id]} (u/session!)]
    (t/set-option! *server* "remain-on-exit" "on" {:scope :pane :target pane-id})
    (t/respawn-pane! *server* pane-id {:kill? true :cmd ["sh" "-c" "exit 3"]})
    (is (u/eventually #(:dead? (t/pane *server* pane-id))))
    (is (= 3 (:dead-status (t/pane *server* pane-id))))
    (t/respawn-pane! *server* pane-id {:shell "echo again; cat"})
    (is (u/screen-contains? *server* pane-id "again"))
    (is (false? (:dead? (t/pane *server* pane-id))))))

(deftest pipe-pane-test
  (let [{:keys [pane-id]} (u/session!)
        f (str (fs/create-temp-file))]
    (t/pipe-pane! *server* pane-id {:cmd ["sh" "-c" (str "cat >> " f)]})
    (t/send-keys! *server* pane-id ["piped" "Enter"])
    (is (u/eventually #(str/includes? (slurp f) "piped")))
    (t/pipe-pane! *server* pane-id)
    (fs/delete f)))

(deftest clear-history-test
  (let [{:keys [pane-id]} (t/new-session! *server* {:shell "seq 1 200; cat" :height 10})]
    (is (u/eventually #(str/includes? (t/capture-pane *server* pane-id {:start "-"}) "\n50\n")))
    (t/clear-history! *server* pane-id)
    (is (not (str/includes? (t/capture-pane *server* pane-id {:start "-"}) "\n50\n")))))
