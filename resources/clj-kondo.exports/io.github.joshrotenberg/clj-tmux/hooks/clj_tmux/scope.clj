(ns hooks.clj-tmux.scope)

;; Both scopes evaluate the optional arguments before binding the resource.
(defmacro with-resource [[binding & args] & body]
  `(let [~binding [~@args]] ~@body))
