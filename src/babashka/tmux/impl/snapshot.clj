(ns babashka.tmux.impl.snapshot
  "Pure indexing and consistency checks for babashka.tmux/snapshot.")

(defn inconsistent! [reason data]
  (throw (ex-info (str "Inconsistent tmux snapshot: " (name reason))
                  (assoc data :type :babashka.tmux/inconsistent-snapshot :reason reason))))

(defn- window-link [{:keys [session-id index id active?]}]
  [[session-id index] {:session-id session-id :index index :window-id id :active? active?}])

(defn- check-link! [links session-id index window-id]
  (when-not (and window-id (= window-id (:window-id (get links [session-id index]))))
    (inconsistent! :missing-link {:session-id session-id :index index :window-id window-id})))

(defn- pane-entry [links {:keys [id session-id window-id window-index] :as pane}]
  ;; list-panes -a repeats panes for every link. Check the context of each
  ;; occurrence before discarding the session and link index.
  (check-link! links session-id (some-> window-index parse-long) window-id)
  [id (dissoc pane :session-id :window-index)])

(defn- add-client [state
                   {:keys [name pid created session-id window-id index pane-id] :as client}]
  (let [created (some-> created parse-long)
        id [name pid created]
        index (some-> index parse-long)]
    (-> state
        (assoc-in [:clients id] (-> client (assoc :created created)
                                    (dissoc :session :session-id :window-id :index :pane-id)))
        (assoc-in [:attachments id] {:session-id session-id :index index
                                     :window-id window-id :pane-id pane-id}))))

(defn- check-counts! [parents count-key children parent-key]
  (let [counts (frequencies (map parent-key (vals children)))]
    (doseq [[id parent] parents]
      (let [expected (count-key parent)
            actual (get counts id 0)]
        (when-not (= expected actual)
          (inconsistent! :count-mismatch {:id id :field count-key
                                          :expected expected :actual actual}))))))

(defn validate!
  "Check references and counts in an assembled or saved snapshot."
  [{:keys [server sessions windows links panes clients attachments]}]
  (when-not (every? map? [server sessions windows links panes clients attachments])
    (inconsistent! :incomplete-snapshot {}))
  (when-not (= (set (keys clients)) (set (keys attachments)))
    (inconsistent! :invalid-attachments {}))
  (doseq [[position {:keys [session-id index window-id]}] links]
    (when-not (contains? sessions session-id)
      (inconsistent! :missing-session {:session-id session-id}))
    (when-not (= position [session-id index])
      (inconsistent! :invalid-link {:position position}))
    (when-not (contains? windows window-id)
      (inconsistent! :missing-window {:window-id window-id})))
  (doseq [{:keys [session-id index window-id pane-id]} (vals attachments)]
    (check-link! links session-id index window-id)
    (when-not (= window-id (:window-id (get panes pane-id)))
      (inconsistent! :missing-pane {:pane-id pane-id :window-id window-id})))
  (doseq [{:keys [window-id]} (vals panes)]
    (when-not (contains? windows window-id)
      (inconsistent! :missing-window {:window-id window-id})))
  (check-counts! sessions :windows links :session-id)
  (check-counts! windows :panes panes :window-id)
  (check-counts! sessions :attached attachments :session-id))

(defn assemble
  "Index rows within one server lifetime. Reject references spanning
  incompatible observations instead of returning a partial graph."
  [before after {session-rows :sessions window-rows :windows
                 pane-rows :panes client-rows :clients :as rows}]
  (when-not (= before after)
    (inconsistent! :server-changed {:before before :after after}))
  (when-not rows (inconsistent! :target-lost {}))
  (let [sessions (into {} (map (juxt :id identity)) session-rows)
        links (into {} (map window-link) window-rows)
        windows (into {} (map (fn [w] [(:id w) (dissoc w :session-id :index :active?)]))
                      window-rows)
        panes (into {} (map #(pane-entry links %)) pane-rows)
        state (reduce add-client
                      {:server before :sessions sessions :windows windows :panes panes
                       :links links :clients {} :attachments {}}
                      client-rows)]
    (validate! state)
    state))
