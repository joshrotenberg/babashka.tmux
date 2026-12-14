(ns babashka.tmux.impl.lifecycle
  "Compare immutable tmux observations without consulting a live server."
  (:require [babashka.tmux.impl.snapshot :as snapshot]))

(defn- focus
  "Each parent has one selection. A window may have multiple links in
  one session, so the selected window ID alone is insufficient."
  [parents children parent-key selection]
  (let [active (reduce (fn [acc child]
                         (let [id (parent-key child)]
                           (when (contains? acc id)
                             (snapshot/inconsistent! :multiple-active {:id id}))
                           (assoc acc id (selection child))))
                       {} (filter :active? (vals children)))]
    (when-not (= (set (keys parents)) (set (keys active)))
      (snapshot/inconsistent! :invalid-focus {:parent-key parent-key}))
    active))

(defn- enrich [records field values]
  (into {} (map (fn [[id row]] [id (assoc row field (get values id))])) records))

(defn- prepare [{:keys [sessions windows links panes clients attachments] :as state}]
  (when (some? state)
    (snapshot/validate! state)
    (assoc state
           :sessions (enrich sessions :active-link
                             (focus sessions links :session-id #(select-keys % [:index :window-id])))
           :windows (enrich windows :active-pane-id (focus windows panes :window-id :id))
           :clients (enrich clients :attachment attachments))))

(defn- resized? [a b]
  (or (not= (:width a) (:width b)) (not= (:height a) (:height b))))

(defn- session-changes [a b]
  (cond-> []
    (not= (:name a) (:name b)) (conj :session-renamed)
    (not= (:active-link a) (:active-link b)) (conj :session-focus-changed)))

(defn- window-changes [a b]
  (cond-> []
    (not= (:name a) (:name b)) (conj :window-renamed)
    (resized? a b) (conj :window-resized)
    (not= (:active-pane-id a) (:active-pane-id b)) (conj :window-focus-changed)))

(defn- link-changes [a b]
  (when (not= (:window-id a) (:window-id b)) [:link-replaced]))

(defn- pane-changes [a b]
  (let [new-process? (and (:pid a) (:pid b) (not= (:pid a) (:pid b)))
        moved? (some #(not= (% a) (% b)) [:window-id :index :left :top])]
    (cond-> []
      moved? (conj :pane-moved)
      (resized? a b) (conj :pane-resized)
      (not= (:title a) (:title b)) (conj :pane-title-changed)
      (and (:dead? b) (or (not (:dead? a)) new-process?)) (conj :pane-died)
      (and (not (:dead? b)) (or (:dead? a) new-process?)) (conj :pane-respawned))))

(defn- client-changes [a b]
  (cond-> []
    (resized? a b) (conj :client-resized)
    (not= (:attachment a) (:attachment b)) (conj :client-attachment-changed)))

(defn- changes [before after created removed compare-rows]
  (for [id (sort (into (set (keys before)) (keys after)))
        :let [a (get before id) b (get after id)]
        type (cond (nil? a) [created]
                   (nil? b) [removed]
                   :else (compare-rows a b))]
    {:type type :id id :before a :after b}))

(defn diff-snapshots [before after]
  (let [a (prepare before)
        b (prepare after)]
    (if (not= (:server a) (:server b))
      ;; IDs are scoped to one server lifetime. A boundary requires a
      ;; fresh baseline, even when all object IDs appear unchanged.
      [{:type (cond (nil? a) :server-started (nil? b) :server-stopped :else :server-replaced)
        :before (:server a) :after (:server b)}]
      (vec (concat
            (changes (:sessions a) (:sessions b) :session-created :session-removed session-changes)
            (changes (:windows a) (:windows b) :window-created :window-removed window-changes)
            (changes (:links a) (:links b) :link-added :link-removed link-changes)
            (changes (:panes a) (:panes b) :pane-created :pane-removed pane-changes)
            (changes (:clients a) (:clients b) :client-attached :client-detached client-changes))))))
