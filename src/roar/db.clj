(ns roar.db
  "Opening the SQLite file, and the few query helpers everything else uses.
   The schema is in roar.migrations."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [roar.migrations :as migrations])
  (:import (org.sqlite SQLiteConfig SQLiteConfig$JournalMode SQLiteConfig$SynchronousMode
                       SQLiteConfig$TransactionMode SQLiteDataSource
                       SQLiteErrorCode SQLiteException)))

(def ^:private row-opts
  {:builder-fn (fn [rs opts]
                 (rs/as-unqualified-modified-maps
                  rs (assoc opts :label-fn #(str/replace % "_" "-"))))})

(defn query
  "All rows of a parameterised statement, as maps with kebab-case keys."
  [conn sql-params]
  (jdbc/execute! conn sql-params row-opts))

(defn query-one
  "The first row, or nil."
  [conn sql-params]
  (jdbc/execute-one! conn sql-params row-opts))

(defn exec!
  "Runs a write and returns the number of rows changed."
  [conn sql-params]
  (:next.jdbc/update-count (jdbc/execute-one! conn sql-params)))

(defn violation
  "Which kind of constraint an exception from a write is about: :unique,
   :foreign-key, :check, or nil if it is something else."
  [e]
  (when (instance? SQLiteException e)
    (condp = (.getResultCode ^SQLiteException e)
      SQLiteErrorCode/SQLITE_CONSTRAINT_UNIQUE :unique
      SQLiteErrorCode/SQLITE_CONSTRAINT_PRIMARYKEY :unique
      SQLiteErrorCode/SQLITE_CONSTRAINT_FOREIGNKEY :foreign-key
      SQLiteErrorCode/SQLITE_CONSTRAINT_CHECK :check
      nil)))

(defn open
  "A datasource for the SQLite file at path, with the schema up to date. Every
   connection gets WAL, a busy timeout and foreign keys, because the refresh
   thread writes while requests read."
  [path]
  (when (or (str/blank? path) (str/includes? path ":memory:"))
    (throw (ex-info "ROAR needs a database file" {:type :invalid})))
  (when-let [dir (.getParentFile (.getAbsoluteFile (java.io.File. ^String path)))]
    (.mkdirs dir))
  (let [config (doto (SQLiteConfig.)
                 (.setJournalMode SQLiteConfig$JournalMode/WAL)
                 (.setSynchronous SQLiteConfig$SynchronousMode/NORMAL)
                 (.setTransactionMode SQLiteConfig$TransactionMode/IMMEDIATE)
                 (.setBusyTimeout 5000)
                 (.enforceForeignKeys true))
        db (doto (SQLiteDataSource. config)
             (.setUrl (str "jdbc:sqlite:" path)))]
    (migrations/migrate! db)
    db))
