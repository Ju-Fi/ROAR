(ns roar.migrations
  "The database schema, as the ordered steps that build it.

   PRAGMA user_version holds the number of steps a database has been through.
   To change the schema, append a step; never edit one that has been released,
   since existing databases will not run it again. Steps spell out their values
   rather than borrow them from the code, which may change later.

   SQLite cannot add a constraint to an existing table, so that takes a rebuild:
   create x_new, copy, drop x, rename x_new. Foreign keys are off meanwhile and
   checked before the commit. Dropping a table drops its indexes and triggers,
   and views that mention it must be dropped first; recreate them all after."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]))

(def ^:private original-schema
  "IF NOT EXISTS, because databases older than versioning have this already
   but report version 0."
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

(defn- keep-sequence
  "Carries over the AUTOINCREMENT counter, so that ids of deleted rows are still
   never reused. To be run before copying."
  [table]
  (str "INSERT INTO sqlite_sequence (name, seq)
        SELECT '" table "_new', seq FROM sqlite_sequence WHERE name = '" table "'"))

(defn- replace-table [table]
  [(str "DROP TABLE " table)
   (str "ALTER TABLE " table "_new RENAME TO " table)])

(def ^:private rule-shape
  "What a rule, or the suggestion of one, may say."
  "CHECK ((field IN ('title', 'tags', 'author') AND op = 'contains')
       OR (field = 'words' AND op IN ('at-least', 'at-most')
           AND value GLOB '[1-9]*' AND value NOT GLOB '*[^0-9]*' AND length(value) <= 7)),
   CHECK (value <> '' AND value = trim(value))")

(def ^:private constraints
  "Has the database itself refuse what the app never means to store."
  (concat
   ;; without last_published_at, which feed_details works out instead
   ["CREATE TABLE feeds_new (
       id INTEGER PRIMARY KEY AUTOINCREMENT,
       url TEXT NOT NULL UNIQUE,
       site_url TEXT,
       title TEXT,
       custom_title TEXT CHECK (custom_title <> ''),
       description TEXT,
       level TEXT NOT NULL DEFAULT 'always'
         CHECK (level IN ('always', 'batch', 'bangers', 'sometimes')),
       level_source TEXT NOT NULL DEFAULT 'auto' CHECK (level_source IN ('auto', 'user')),
       level_changed_at INTEGER NOT NULL,
       bucket TEXT NOT NULL DEFAULT 'occasional reads'
         CHECK (bucket IN ('special friends', 'occasional reads', 'deep cuts', 'fond memories')),
       bucket_changed_at INTEGER NOT NULL,
       added_at INTEGER NOT NULL,
       last_error TEXT,
       etag TEXT,
       last_modified TEXT,
       deleted_at INTEGER,
       -- only the user calls a blog sometimes foods
       CHECK (level <> 'sometimes' OR level_source = 'user')) STRICT"
    (keep-sequence "feeds")
    "INSERT INTO feeds_new (id, url, site_url, title, custom_title, description, level,
                            level_source, level_changed_at, bucket, bucket_changed_at, added_at,
                            last_error, etag, last_modified, deleted_at)
     SELECT id, url, site_url, title, nullif(custom_title, ''), description, level,
            CASE level WHEN 'sometimes' THEN 'user' ELSE level_source END,
            level_changed_at, bucket, bucket_changed_at, added_at,
            last_error, etag, last_modified, deleted_at
     FROM feeds"]
   (replace-table "feeds")

   ["CREATE TABLE posts_new (
       id INTEGER PRIMARY KEY AUTOINCREMENT,
       feed_id INTEGER NOT NULL REFERENCES feeds(id) ON DELETE CASCADE,
       guid TEXT NOT NULL,
       url TEXT,
       title TEXT NOT NULL,
       author TEXT,
       published_at INTEGER NOT NULL,
       tags TEXT NOT NULL DEFAULT '',
       word_count INTEGER NOT NULL DEFAULT 0 CHECK (word_count >= 0),
       opened_at INTEGER,
       read_fraction REAL NOT NULL DEFAULT 0 CHECK (read_fraction BETWEEN 0 AND 1),
       position TEXT,
       rating INTEGER NOT NULL DEFAULT 0 CHECK (rating IN (-1, 0, 1)),
       source_hash TEXT,
       UNIQUE (feed_id, guid),
       -- nothing is read without being opened
       CHECK (opened_at IS NOT NULL OR (read_fraction = 0 AND position IS NULL))) STRICT"
    (keep-sequence "posts")
    "INSERT INTO posts_new (id, feed_id, guid, url, title, author, published_at, tags, word_count,
                            opened_at, read_fraction, position, rating, source_hash)
     SELECT id, feed_id, guid, url, title, author, published_at, tags, word_count,
            opened_at, read_fraction, position, rating, source_hash
     FROM posts"]
   (replace-table "posts")
   ["CREATE INDEX posts_by_feed_date ON posts (feed_id, published_at DESC, id DESC)"
    "CREATE INDEX posts_by_date ON posts (published_at)"
    ;; a virtual table cannot have a foreign key; this also runs for cascades
    "CREATE TRIGGER posts_leave_search AFTER DELETE ON posts
     BEGIN DELETE FROM posts_fts WHERE rowid = old.id; END"
    "CREATE VIEW feed_details AS
     SELECT f.*, (SELECT max(p.published_at) FROM posts p WHERE p.feed_id = f.id) AS last_published_at
     FROM feeds f"]

   ;; OR IGNORE leaves out repeats, the oldest staying, and rows that could
   ;; never have worked as rules
   [(str "CREATE TABLE rules_new (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            feed_id INTEGER REFERENCES feeds(id) ON DELETE CASCADE,
            field TEXT NOT NULL,
            op TEXT NOT NULL,
            value TEXT NOT NULL,
            " rule-shape ") STRICT")
    ;; NULL means every feed, and NULLs count as distinct unless replaced
    "CREATE UNIQUE INDEX rules_are_distinct ON rules_new (coalesce(feed_id, 0), field, op, value)"
    (keep-sequence "rules")
    "INSERT OR IGNORE INTO rules_new (id, feed_id, field, op, value)
     SELECT id, feed_id, field, op, value FROM rules ORDER BY id"]
   (replace-table "rules")

   [(str "CREATE TABLE dismissed_suggestions_new (
            feed_id INTEGER NOT NULL REFERENCES feeds(id) ON DELETE CASCADE,
            field TEXT NOT NULL,
            op TEXT NOT NULL,
            value TEXT NOT NULL,
            PRIMARY KEY (feed_id, field, op, value),
            " rule-shape ") STRICT")
    "INSERT OR IGNORE INTO dismissed_suggestions_new (feed_id, field, op, value)
     SELECT feed_id, field, op, value FROM dismissed_suggestions
     WHERE feed_id IN (SELECT id FROM feeds)"]
   (replace-table "dismissed_suggestions")

   ;; a setting left out here goes back to its default
   ["CREATE TABLE settings_new (
       key TEXT PRIMARY KEY,
       value TEXT NOT NULL,
       CHECK (CASE key
                WHEN 'slider' THEN value GLOB '[0-9]*' AND CAST(value AS REAL) BETWEEN 0 AND 1
                WHEN 'posts-per-feed' THEN value NOT GLOB '*[^0-9]*'
                                           AND CAST(value AS INTEGER) BETWEEN 1 AND 20
                WHEN 'threshold' THEN value GLOB '[0-9]*' AND CAST(value AS REAL) BETWEEN 1 AND 5
                ELSE value <> '' END)) STRICT"
    "INSERT OR IGNORE INTO settings_new (key, value) SELECT key, value FROM settings"]
   (replace-table "settings")))

(def steps
  "Step n takes a database from version n-1 to n."
  [original-schema
   constraints])

(defn- version [conn]
  (:user_version (jdbc/execute-one! conn ["PRAGMA user_version"])))

(defn- check-foreign-keys! [conn]
  (when-let [broken (seq (jdbc/execute! conn ["PRAGMA foreign_key_check"]))]
    (throw (ex-info (str "The database was not upgraded, because rows refer to others that are missing, in: "
                         (str/join ", " (sort (distinct (map #(some % [:table :pragma_foreign_key_check/table])
                                                             broken)))))
                    {:type :invalid :broken broken}))))

(defn migrate!
  "Brings the database behind `db` up to date in one transaction: either every
   missing step happens or none. Refuses a database from a newer ROAR."
  ([db] (migrate! db steps))
  ([db steps]
   (with-open [conn (jdbc/get-connection db)]
     ;; has no effect inside a transaction, so it comes first
     (jdbc/execute! conn ["PRAGMA foreign_keys = OFF"])
     ;; the transaction locks at once, so two ROARs starting together take turns
     (jdbc/with-transaction [tx conn]
       (let [from (version tx)
             to (count steps)]
         (when (> from to)
           (throw (ex-info (str "This database is from a newer ROAR (version " from
                                "; this one knows up to " to "). Update ROAR to open it.")
                           {:type :invalid})))
         (when (< from to)
           (doseq [step (drop from steps)
                   statement step]
             (jdbc/execute! tx [statement]))
           (check-foreign-keys! tx)
           (jdbc/execute! tx [(str "PRAGMA user_version = " to)])))))))
