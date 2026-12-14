(ns babashka.tmux.impl.batch
  "Validation and sequential execution of structured tmux commands."
  (:require [babashka.tmux.impl :as impl]
            [clojure.string :as str]))

(defn- batch-error [e index status completed unsent]
  ;; Preserve the transport error type and cause. Never include the input
  ;; vectors here, since options may hold private stdin data.
  (ex-info (str "tmux batch command " index ": " (ex-message e))
           (merge {:type :babashka.tmux/batch-failed} (ex-data e)
                  {:index index :status status :completed completed :unsent (vec unsent)})
           e))

(defn- invalid! [message]
  (throw (ex-info message {:type :babashka.tmux/invalid-batch})))

(defn- prepare [server command]
  (when-not (vector? command)
    (invalid! "Expected a command vector"))
  (let [[opts args] (if (map? (first command))
                      [(first command) (subvec command 1)]
                      [{} command])
        timeout (get opts :timeout-ms (:timeout-ms server))]
    (when-not (and (seq args) (every? string? args)
                   (not (str/blank? (first args)))
                   (not (str/starts-with? (first args) "-")))
      (invalid! "Expected a tmux command name followed by string arguments"))
    (when-not (every? #{:in :timeout-ms} (keys opts))
      (invalid! "Only :in and :timeout-ms are supported in a batch command"))
    (when (and (contains? opts :in) (not (string? (:in opts))))
      (invalid! "Expected a string for :in"))
    (when (and (or (contains? opts :timeout-ms) (some? timeout))
               (not (pos-int? timeout)))
      (invalid! "Expected a positive integer for :timeout-ms"))
    [(impl/checked-argv args) opts]))

(defn- execute [server size completed [args opts]]
  (let [i (count completed)]
    ;; Don't let a known disconnect start a subprocess-only step.
    (when (some-> server :control :closed realized?)
      (throw (batch-error (ex-info "Control connection is closed"
                                   {:type :babashka.tmux.control/closed})
                          i :not-sent completed (range i size))))
    (try
      (conj completed {:index i :out (impl/run server args opts)})
      (catch Exception e
        (when (instance? InterruptedException e)
          (.interrupt (Thread/currentThread)))
        (let [status (if (:exit (ex-data e)) :failed :indeterminate)]
          (throw (batch-error e i status completed (range (inc i) size))))))))

(defn run [server commands]
  (when-not (sequential? commands)
    (invalid! "Expected a sequence of command vectors"))
  (let [commands (vec commands)
        indexes (range (count commands))
        prepared (mapv (fn [i command]
                         (try (prepare server command)
                              (catch Exception e
                                (throw (batch-error e i :not-sent [] indexes)))))
                       indexes commands)]
    (reduce (partial execute server (count commands)) [] prepared)))
