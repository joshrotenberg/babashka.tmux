(ns babashka.tmux.lifecycle
  "Compatibility namespace. New code can require clj-tmux.lifecycle."
  (:require [babashka.tmux.compat :as compat]
            [clj-tmux.lifecycle :as api]))

(def state api/state)
(def resync! api/resync!)
(def stop! api/stop!)
(def watch api/watch)

(compat/copy-docs! 'babashka.tmux.lifecycle 'clj-tmux.lifecycle)
