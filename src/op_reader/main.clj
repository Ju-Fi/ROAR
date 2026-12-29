(ns op-reader.main
  "The command line: open the database, start refreshing, serve."
  (:require [clojure.string :as str]
            [op-reader.app :as app]
            [op-reader.db :as db]
            [op-reader.demo :as demo]
            [op-reader.refresh :as refresh]
            [org.httpkit.server :as http])
  (:gen-class))

(def usage
  "op-reader: an RSS reader without unread counts.

Usage: bin/op-reader [options]
       java -jar op-reader.jar [options]

  --port N           port to listen on (default 7777)
  --host HOST        address to listen on (default 127.0.0.1)
  --db PATH          database file (default data/op-reader.db)
  --allow-host NAME  also accept requests addressed to NAME (repeatable)
  --demo             try it with invented blogs in a throwaway database
  --help             show this help")

(defn parse-args
  "Options from command-line arguments, or ex-info naming the problem."
  [args]
  (loop [opts {:port 7777 :host "127.0.0.1" :db "data/op-reader.db" :allow-hosts #{}}
         [flag value & more :as remaining] args]
    (let [value! #(or value (throw (ex-info (str flag " needs a value.") {:type :invalid})))]
      (case flag
        nil opts
        "--help" (recur (assoc opts :help true) (rest remaining))
        "--demo" (recur (assoc opts :demo true) (rest remaining))
        "--port" (let [port (parse-long (value!))]
                   (when-not (and port (< 0 port 65536))
                     (throw (ex-info "--port must be a number from 1 to 65535." {:type :invalid})))
                   (recur (assoc opts :port port) more))
        "--host" (let [v (value!)] (recur (assoc opts :host v) more))
        "--db" (let [v (value!)] (recur (assoc opts :db v) more))
        "--allow-host" (let [v (value!)] (recur (update opts :allow-hosts conj v) more))
        (throw (ex-info (str "Unknown option: " flag) {:type :invalid}))))))

(defn- demo-db-path []
  (let [file (java.io.File/createTempFile "op-reader-demo" ".db")]
    (.deleteOnExit file)
    ;; SQLite's side files, in case it cannot tidy them itself
    (doseq [suffix ["-wal" "-shm"]]
      (.deleteOnExit (java.io.File. (str file suffix))))
    (str file)))

(defn- fetch-imported!
  "Fills freshly imported blogs without holding up the import request."
  [database]
  (future
    (try (refresh/refresh-new! database)
         (catch Exception e
           (binding [*out* *err*]
             (println "Fetching imported blogs failed:" (ex-message e)))))))

(defn start!
  "Starts the server described by `opts`; returns a 0-arg stop function."
  [{:keys [port host db demo allow-hosts]}]
  (let [database (db/open (if demo (demo-db-path) db))
        now (System/currentTimeMillis)
        _ (when demo (demo/seed! database now))
        _ (app/tidy! database now)
        handler (requiring-resolve 'op-reader.web/handler)
        ;; listening on a specific address implies it may be used to reach us
        allowed (cond-> (set allow-hosts)
                  (not (#{"0.0.0.0" "::"} host)) (conj host))
        stop-server (http/run-server (handler database {:allowed-hosts allowed
                                                        :on-import #(fetch-imported! database)})
                                     {:ip host :port port})
        stop-refresh (if demo (constantly nil) (refresh/start! database))]
    (fn [] (stop-refresh) (stop-server) nil)))

(defn -main [& args]
  (try
    (let [{:keys [help host port] :as opts} (parse-args args)]
      (if help
        (println usage)
        (do (start! opts)
            (println (str "op-reader is running at http://"
                          (cond (#{"0.0.0.0" "::"} host) "127.0.0.1"
                                (str/includes? host ":") (str "[" host "]")
                                :else host)
                          ":" port "/"))
            @(promise))))
    (catch clojure.lang.ExceptionInfo e
      (binding [*out* *err*]
        (println (ex-message e))
        (println)
        (println usage))
      (System/exit 2))
    (catch java.net.BindException _
      (binding [*out* *err*]
        (println "That port is already in use. Try --port with another number."))
      (System/exit 1))))
