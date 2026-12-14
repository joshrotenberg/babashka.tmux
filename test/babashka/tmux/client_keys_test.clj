(ns babashka.tmux.client-keys-test
  (:require [babashka.tmux :as t]
            [babashka.tmux.control :as c]
            [babashka.tmux.test-util :as u :refer [*server*]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each u/with-server)

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest client-key-destination
  (let [{a :session-id pa :pane-id} (u/session! {:name "one"})
        {b :session-id pb :pane-id} (u/session! {:name "two"})
        marker #(t/show-option *server* "@received" {:scope :global})]
    (t/bind-key! *server* "F12" ["set-option" "-gF" "@received" "#{client_name} #{session_name}"]
                 {:table "root"})
    (c/with-connection [sender *server* {:session a}]
      (c/with-connection [receiver *server* {:session b}]
        (let [client (:name (first (t/list-clients *server* {:target b})))
              srv (c/server sender)]
          (doseq [transport [*server* srv]]
            (testing "pane input bypasses the client's binding"
              (t/send-keys! transport pb "F12")
              (t/send-keys! transport pb "typed" {:literal? true})
              (is (u/screen-contains? *server* pb "typed"))
              (is (nil? (marker))))
            (testing "a binding sees the selected client and session"
              (is (nil? (t/send-client-keys! transport client ["F12"])))
              (is (u/eventually #(= (str client " two") (marker))))
              (is (= pa (t/query srv pa "#{pane_id}")))
              (t/unset-option! *server* "@received" {:scope :global})))
          (is (= ::t/invalid-target (:type (failure #(t/send-keys! srv pa "F12" {:client client})))))
          (doseq [key [nil [] "" [nil]]]
            (is (= ::t/invalid-argument (:type (failure #(t/send-client-keys! srv client key))))))
          (doseq [[usage missing] [["[-c target-client]" "-K"] ["[-K]" "-c"]]]
            (with-redefs [t/list-commands (constantly [{:name "send-keys" :usage usage}])]
              (is (= [::t/unsupported missing]
                     ((juxt :type :flag) (failure #(t/send-client-keys! srv client "F12")))))))
          (c/close! receiver)
          (is (= ::t/client-not-found (:type (failure #(t/send-client-keys! srv client "F12")))))
          (is (nil? (marker))))))))

(deftest read-only-clients
  (let [{s :session-id} (u/session!)]
    (c/with-connection [observer *server* {:session s :read-only? true}]
      (c/with-connection [writer *server* {:session s}]
        (let [clients (t/list-clients *server*)
              writable (:name (first (remove :readonly? clients)))
              readonly (:name (first (filter :readonly? clients)))]
          (is (= ::t/read-only-client
                 (:type (failure #(t/send-client-keys! (c/server writer) readonly "F12")))))
          (is (= ::t/read-only-client
                 (:type (failure #(t/send-client-keys! (c/server observer) writable "F12"))))))))))
