(ns op-reader.db
  "SQLite schema and the few query helpers everything else uses."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (org.sqlite SQLiteConfig SQLiteConfig$JournalMode SQLiteConfig$SynchronousMode
                       SQLiteConfig$TransactionMode SQLiteDataSource)))

(def ^:private schema
  ["CREATE TABLE IF NOT EXISTS feeds (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      url TEXT NOT NULL,
      site_url TEXT,
      title TEXT,
      custom_title TEXT,
      description TEXT,
      level TEXT NOT NULL DEFAULT 'always',
      level_source TEXT NOT NULL DEFAULT 'auto',
      level_changed_at INTEGER NOT NULL,
      bucket TEXT NOT NULL DEFAULT 'occasional reads',
      bucket_changed_at INTEGER NOT NULL,
      added_at INTEGER NOT NULL,
      last_published_at INTEGER,
      last_error TEXT,
      etag TEXT,
      last_modified TEXT,
      deleted_at INTEGER)"
   ;; every address a feed has been known by, so redirects and repeats find it
   "CREATE TABLE IF NOT EXISTS feed_aliases (
      url_key TEXT PRIMARY KEY,
      feed_id INTEGER NOT NULL REFERENCES feeds(id) ON DELETE CASCADE)"
   "CREATE TABLE IF NOT EXISTS posts (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      feed_id INTEGER NOT NULL REFERENCES feeds(id) ON DELETE CASCADE,
      guid TEXT NOT NULL,
      url TEXT,
      title TEXT NOT NULL,
      author TEXT,
      published_at INTEGER NOT NULL,
      tags TEXT NOT NULL DEFAULT '',
      word_count INTEGER NOT NULL DEFAULT 0,
      opened_at INTEGER,
      read_fraction REAL NOT NULL DEFAULT 0,
      position TEXT,
      rating INTEGER NOT NULL DEFAULT 0,
      source_hash TEXT,
      UNIQUE (feed_id, guid))"
   "CREATE INDEX IF NOT EXISTS posts_by_feed_date ON posts (feed_id, published_at DESC, id DESC)"
   "CREATE INDEX IF NOT EXISTS posts_by_date ON posts (published_at)"
   ;; bodies live apart so that lists never page through article HTML
   "CREATE TABLE IF NOT EXISTS post_bodies (
      post_id INTEGER PRIMARY KEY REFERENCES posts(id) ON DELETE CASCADE,
      content_html TEXT NOT NULL)"
   "CREATE VIRTUAL TABLE IF NOT EXISTS posts_fts USING fts5 (
      title, body, prefix = '1 2 3', tokenize = 'unicode61 remove_diacritics 2')"
   "CREATE TABLE IF NOT EXISTS rules (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      feed_id INTEGER REFERENCES feeds(id) ON DELETE CASCADE,
      field TEXT NOT NULL,
      op TEXT NOT NULL,
      value TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS dismissed_suggestions (
      feed_id INTEGER NOT NULL,
      field TEXT NOT NULL,
      op TEXT NOT NULL,
      value TEXT NOT NULL,
      PRIMARY KEY (feed_id, field, op, value))"
   "CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)"])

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

(defn open
  "A datasource for the SQLite file at path, with the schema in place. Every
   connection gets WAL, a busy timeout and foreign keys, because the refresh
   thread writes while requests read."
  [path]
  (when (or (str/blank? path) (str/includes? path ":memory:"))
    (throw (ex-info "op-reader needs a database file" {:type :invalid})))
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
    (with-open [conn (jdbc/get-connection db)]
      (doseq [statement schema]
        (jdbc/execute! conn [statement])))
    db))
