(ns babashka.tmux.impl.menu
  "Encode menu text and nested commands before displaying a menu."
  (:require [babashka.tmux.impl :as impl]
            [clojure.string :as str]))

(defn- invalid! [message]
  (throw (ex-info message {:type :babashka.tmux/invalid-argument})))

(defn- item-args [item]
  (if (= item :separator)
    [""]
    (let [{:keys [label key command]} item
          text (impl/overlay-text label)]
      (when-not (or (nil? key) (and (string? key) (not (str/blank? key))
                                    (impl/control-safe? [key])))
        (invalid! "Expected a menu shortcut key name"))
      (when-not (and (vector? command) (seq command) (every? string? command)
                     (not (str/blank? (first command))) (impl/control-safe? command))
        (invalid! "Expected one tmux command as a vector of single-line strings"))
      ;; A leading '-' disables a menu entry. A neutral style lets a
      ;; literal label start with a dash without changing its shortcut.
      [(if (str/starts-with? text "-") (str "#[default]" text) text)
       (or key "")
       ;; tmux expands this field once before parsing the nested command.
       (str/replace (impl/command-line command) "#" "#{?pane_id,##,}")])))

(defn arguments [items title]
  (when-not (and (sequential? items) (some map? items))
    (invalid! "Expected at least one menu item"))
  (into (if (some? title) ["-T" (impl/overlay-text title) "--"] ["--"])
        (mapcat item-args) items))
