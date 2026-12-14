(ns clj-tmux.impl.scope
  "Resource ownership for lexical tmux scopes."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clj-tmux.impl :as impl]
            [clojure.string :as str])
  (:import [java.util.concurrent TimeUnit]))

(set! *warn-on-reflection* true)

(defn with-cleanup
  "Run cleanup exactly once. A cleanup failure never hides a body failure."
  [body cleanup]
  (let [result (try
                 (body)
                 (catch Throwable original
                   (try (cleanup)
                        (catch Throwable secondary
                          (when-not (identical? original secondary)
                            (.addSuppressed original secondary))))
                   (throw original)))]
    (cleanup)
    result))

(defn- probe-pid [server]
  (try
    (-> (impl/run server ["display-message" "-p" "#{pid}"] {:timeout-ms 5000})
        str/trim parse-long)
    (catch clojure.lang.ExceptionInfo e
      ;; The socket can appear just before the server starts listening.
      (when-not (impl/no-server? e) (throw e)))))

(defn- await-server! [server proc socket-key]
  (let [deadline (+ (System/nanoTime) 5000000000)]
    (loop []
      ;; Remember the first socket even if probing it fails partway through
      ;; setup. Never infer ownership just from the path at teardown.
      (when-not @socket-key
        (vreset! socket-key (impl/file-key (:socket-path server))))
      (cond
        (not (p/alive? proc))
        (throw (ex-info "Temporary tmux server exited before startup"
                        {:type :babashka.tmux.impl.scope/startup-failed :err (:err (deref proc 1000 nil))}))

        (>= (System/nanoTime) deadline)
        (throw (ex-info "Timed out starting temporary tmux server" {:type :babashka.tmux.impl.scope/startup-timeout}))

        :else
        (if-let [pid (when @socket-key (probe-pid server))]
          (when-not (= pid (.pid ^Process (:proc proc)))
            (vreset! socket-key nil)
            (throw (ex-info "Unexpected server on temporary socket" {:type :babashka.tmux.impl.scope/server-changed})))
          (do (Thread/sleep 10) (recur)))))))

(defn- stop-server! [proc]
  ;; -D keeps the server in this exact process. Never send kill-server to
  ;; whatever may now be listening at the same path.
  (let [^Process child (:proc proc)]
    (when (.isAlive child)
      (.destroy child)
      (when-not (.waitFor child 2000 TimeUnit/MILLISECONDS)
        (.destroyForcibly child)
        (when-not (.waitFor child 2000 TimeUnit/MILLISECONDS)
          (throw (ex-info "Temporary tmux server did not stop" {:type :babashka.tmux.impl.scope/shutdown-timeout})))))))

(defn- remove-empty-dir! [dir]
  ;; Leave any replacement socket or unrelated files in place.
  (try (fs/delete-if-exists dir)
       (catch java.nio.file.DirectoryNotEmptyException _ nil)))

(defn- remove-owned! [path key]
  (when (and key (= key (impl/file-key path)))
    (fs/delete-if-exists path)))

(defn call-with-temp-server [opts f]
  (when (or (not (map? opts)) (seq (remove #{:tmux :config} (keys opts)))
            (nil? (get opts :config "/dev/null")))
    (throw (ex-info "Expected only :tmux and a non-nil :config for a temporary server"
                    {:type :babashka.tmux.impl.scope/invalid-options})))
  (let [dir (fs/create-temp-dir {:dir "/tmp" :prefix "bbtmux-" :posix-file-permissions "rwx------"})
        path (str (fs/path dir "server"))
        pin (fs/path dir "original")
        server (merge {:socket-path path :config "/dev/null"} opts)]
    (with-cleanup
      (fn []
        (let [argv (impl/checked-argv (conj (impl/base-argv server) "-D"))
              proc (apply p/process {:out :string :err :string} argv)
              socket-key (volatile! nil)]
          (with-cleanup
            (fn []
              (await-server! server proc socket-key)
              ;; A hard link keeps the inode allocated across unlink/restart.
              ;; Comparing a saved inode alone would allow immediate reuse.
              (fs/create-link pin path)
              (when-not (= @socket-key (impl/file-key pin))
                (throw (ex-info "Temporary socket changed during setup" {:type :babashka.tmux.impl.scope/server-changed})))
              (f server))
            (fn []
              (stop-server! proc)
              (with-cleanup #(remove-owned! path @socket-key)
                            #(remove-owned! pin @socket-key))))))
      #(remove-empty-dir! dir))))
