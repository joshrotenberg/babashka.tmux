(ns babashka.tmux.compat
  "Metadata for the original public namespaces.")

(defn copy-docs! [legacy current]
  ;; Keep explicit defs visible to static tools and preserve REPL help.
  (let [source (ns-publics current)]
    (doseq [[sym v] (ns-publics legacy)]
      (alter-meta! v merge (select-keys (meta (get source sym)) [:doc :arglists])))))
