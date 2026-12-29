(ns roar.main-test
  (:require [clojure.test :refer [deftest is]]
            [roar.main :as main]
            [roar.refresh :as refresh]
            [org.httpkit.server :as http]))

(deftest arguments
  (is (= {:port 7777 :host "127.0.0.1" :db "data/roar.db" :allow-hosts #{}} (main/parse-args [])))
  (is (= {:port 80 :host "0.0.0.0" :db "x.db" :allow-hosts #{"a" "b"} :demo true :help true}
         (main/parse-args ["--port" "80" "--host" "0.0.0.0" "--db" "x.db" "--allow-host" "a"
                           "--allow-host" "b" "--demo" "--help"])))
  (doseq [bad [["--port" "x"] ["--port"] ["--nope"]]]
    (is (thrown? clojure.lang.ExceptionInfo (main/parse-args bad)))))

(deftest a-database-from-before-the-rename-is-still-found
  (is (= "data/roar.db" (main/db-path "data/roar.db" #{})))
  (is (= "data/op-reader.db" (main/db-path "data/roar.db" #{"data/op-reader.db"})))
  (is (= "data/roar.db" (main/db-path "data/roar.db" #{"data/op-reader.db" "data/roar.db"})))
  (is (= "x.db" (main/db-path "x.db" #{"data/op-reader.db"})) "a path the user gave is left alone"))

(deftest demo-serves-the-menu
  (let [served (atom nil)]
    (with-redefs [http/run-server (fn [handler options]
                                    (reset! served [handler options])
                                    (fn [& _]))]
      (let [stop (main/start! (assoc (main/parse-args []) :demo true))
            [handler options] @served]
        (is (= {:ip "127.0.0.1" :port 7777} options))
        (is (= 200 (:status (handler {:request-method :get :uri "/" :scheme :http
                                      :headers {"host" "localhost:7777"}}))))
        (stop)))))

(deftest importing-starts-a-fetch
  (let [served (atom nil)
        fetched (promise)]
    (with-redefs [http/run-server (fn [handler _] (reset! served handler) (fn [& _]))
                  refresh/refresh-new! (fn [_] (deliver fetched true))]
      (let [stop (main/start! (assoc (main/parse-args []) :demo true))]
        (@served {:request-method :post :uri "/api/import" :scheme :http
                  :headers {"host" "localhost:7777" "origin" "http://localhost:7777"}
                  :body (java.io.ByteArrayInputStream.
                         (.getBytes "<opml><body><outline xmlUrl='https://i.example.com/f'/></body></opml>"))})
        (is (true? (deref fetched 5000 false)))
        (stop)))))
