(ns babashka.tmux.control
  "Compatibility namespace. New code can require clj-tmux.control."
  (:require [babashka.tmux.compat :as compat]
            [clj-tmux.control :as api]))

(def quote-arg api/quote-arg)
(def command-line api/command-line)
(def split-commands api/split-commands)
(def decode-output api/decode-output)
(def parse-notification api/parse-notification)
(def open? api/open?)
(def command! api/command!)
(def add-listener! api/add-listener!)
(def remove-listener! api/remove-listener!)
(def connect api/connect)
(def close! api/close!)

(defmacro with-connection [bindings & body]
  `(api/with-connection ~bindings ~@body))

(def server api/server)
(def subscribe! api/subscribe!)
(def unsubscribe! api/unsubscribe!)
(def output-source api/output-source)

(compat/copy-docs! 'babashka.tmux.control 'clj-tmux.control)
