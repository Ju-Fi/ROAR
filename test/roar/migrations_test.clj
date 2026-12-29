(ns roar.migrations-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [roar.app :as app]
            [roar.curate :as curate]
            [roar.db :as db]
            [roar.migrations :as migrations]
            [roar.temp-db :refer [*db* call-with-db]])
  (:import (org.sqlite SQLiteDataSource)))

(use-fixtures :each call-with-db)

(def ^:private now 1700000000000)

(defn- with-file [f]
  (let [path (str (java.io.File/createTempFile "roar-migration" ".db"))]
    (try (f path)
         (finally (doseq [suffix ["" "-wal" "-shm"]]
                    (.delete (java.io.File. (str path suffix))))))))

(defn- raw
  "The file as plain SQLite sees it, foreign keys unenforced."
  [path]
  (doto (SQLiteDataSource.) (.setUrl (str "jdbc:sqlite:" path))))

(defn- old-database!
  "A database as ROAR left it before versioning, with some untidy rows."
  [path]
  (let [old (raw path)]
    (doseq [statement (concat
                       (first migrations/steps)
                       ["INSERT INTO feeds (id, url, title, custom_title, level, level_changed_at,
                                            bucket_changed_at, added_at, last_published_at)
                         VALUES (1, 'https://a.example.com/feed', 'A', 'Mine', 'batch', 5, 6, 7, 1),
                                (2, 'https://b.example.com/feed', 'B', NULL, 'sometimes', 5, 6, 7, NULL),
                                (9, 'https://gone.example.com/feed', 'Gone', NULL, 'always', 5, 6, 7, NULL)"
                        "DELETE FROM feeds WHERE id = 9"
                        "INSERT INTO feed_aliases VALUES ('a.example.com/feed', 1)"
                        "INSERT INTO posts (id, feed_id, guid, title, published_at, tags, word_count,
                                            opened_at, read_fraction, position, rating, source_hash)
                         VALUES (3, 1, 'g', 'Lantern', 100, 'x', 12, 50, 0.5, '1:2', 1, 'h'),
                                (4, 1, 'h', 'Later', 200, '', 0, NULL, 0, NULL, 0, NULL)"
                        "INSERT INTO post_bodies VALUES (3, '<p>body</p>'), (4, '')"
                        "INSERT INTO posts_fts (rowid, title, body) VALUES (3, 'Lantern', 'body')"
                        "INSERT INTO rules (id, feed_id, field, op, value)
                         VALUES (1, NULL, 'title', 'contains', 'ad'), (2, NULL, 'title', 'contains', 'ad'),
                                (3, 1, 'title', 'contains', 'ad'), (4, 1, 'words', 'at-least', 'lots'),
                                (8, 1, 'tags', 'contains', 'y')"
                        "DELETE FROM rules WHERE id = 8"
                        "INSERT INTO dismissed_suggestions
                         VALUES (1, 'title', 'contains', 'z'), (77, 'title', 'contains', 'z')"
                        "INSERT INTO settings VALUES ('slider', '0.25'), ('share-token', 'secret')"])]
      (jdbc/execute! old [statement]))
    old))

(defn- schema [db]
  (set (map (juxt :type :name :sql) (db/query db ["SELECT type, name, sql FROM sqlite_schema"]))))

(defn- version [db]
  (:user-version (db/query-one db ["PRAGMA user_version"])))

(deftest an-old-database-is-upgraded
  (with-file
    (fn [path]
      (old-database! path)
      (let [db (db/open path)]
        (is (= (count migrations/steps) (version db)))
        (is (= (schema *db*) (schema db)) "the same schema as a new database")
        (is (= [["Mine" "batch" "auto" 200] ["B" "sometimes" "user" nil]]
               (with-open [conn (jdbc/get-connection db)]
                 (mapv (juxt :title :level :level-source :last-published-at)
                       (#'app/active-feeds conn)))))
        (is (= {:id 3 :feed-id 1 :guid "g" :url nil :title "Lantern" :author nil :published-at 100
                :tags "x" :word-count 12 :opened-at 50 :read-fraction 0.5 :position "1:2"
                :rating 1 :source-hash "h"}
               (db/query-one db ["SELECT * FROM posts WHERE id = 3"])))
        (is (= 2 (count (db/query db ["SELECT * FROM post_bodies"]))) "nothing cascaded")
        (is (= [1] (map :feed-id (db/query db ["SELECT * FROM feed_aliases"]))))
        (is (= ["Lantern"] (map :title (:posts (app/search db now "lantern")))))
        (is (= [1 3] (map :id (db/query db ["SELECT id FROM rules ORDER BY id"])))
            "the oldest of two equal rules stays; one that cannot work goes")
        (is (= [1] (map :feed-id (db/query db ["SELECT * FROM dismissed_suggestions"]))))
        (is (= 0.25 (:slider (app/settings db))))
        (is (= "secret" (app/share-token db)))
        (testing "ids of deleted rows are not used again"
          (is (= 9 (:id (app/add-rule! db {:feed-id 1 :field "tags" :op "contains" :value "new"}))))
          (is (= 10 (:id (app/store-feed! db now "https://c.example.com/feed" {:title "C"} {})))))
        (testing "opening again changes nothing"
          (let [before (schema db)]
            (is (= before (schema (db/open path))))))))))

(deftest a-failed-upgrade-changes-nothing
  (with-file
    (fn [path]
      (let [old (old-database! path)
            before (schema old)]
        (jdbc/execute! old ["INSERT INTO posts (feed_id, guid, title, published_at)
                             VALUES (55, 'g', 'orphan', 1)"])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing, in: posts$" (db/open path)))
        (is (= 0 (version old)))
        (is (= before (schema old)))
        (is (= 3 (count (db/query old ["SELECT id FROM posts"]))))))))

(deftest a-newer-database-is-refused
  (with-file
    (fn [path]
      (jdbc/execute! (raw path) ["PRAGMA user_version = 999"])
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"newer ROAR" (db/open path)))
      (is (= #{} (schema (raw path)))))))

(deftest starting-twice-at-once-is-safe
  (with-file
    (fn [path]
      (old-database! path)
      (let [opened (doall (repeatedly 4 #(future (version (db/open path)))))]
        (is (= (repeat 4 (count migrations/steps)) (map deref opened)))))))

(defn- refused [& sql-params]
  (try (db/exec! *db* (vec sql-params)) nil
       (catch java.sql.SQLException e (or (db/violation e) (ex-message e)))))

(deftest the-database-refuses-nonsense
  (let [{feed :id} (app/store-feed! *db* now "https://a.example.com/feed"
                                    {:title "A" :posts [{:guid "1" :title "Lantern" :published-at 5
                                                         :content-html "<p>x</p>"}]} {})]
    (doseq [change ["level = 'never'" "bucket = 'bin'" "level_source = 'me'" "level = 'sometimes'"
                    "custom_title = ''"]]
      (is (= :check (refused (str "UPDATE feeds SET " change))) change))
    (doseq [change ["rating = 2" "opened_at = 1, read_fraction = 1.5" "read_fraction = 0.5"
                    "position = '1:1'" "word_count = -1"]]
      (is (= :check (refused (str "UPDATE posts SET " change))) change))
    (is (string? (refused "UPDATE posts SET published_at = 'yesterday'")) "types are strict")
    (is (= :unique (refused "INSERT INTO feeds (url, level_changed_at, bucket_changed_at, added_at)
                             VALUES ('https://a.example.com/feed', 1, 1, 1)")))
    (doseq [table ["rules" "dismissed_suggestions"]
            :let [insert (str "INSERT INTO " table " (feed_id, field, op, value) VALUES (?, ?, ?, ?)")]]
      (doseq [[field op value] [["size" "contains" "x"] ["title" "at-least" "x"] ["title" "contains" ""]
                                ["title" "contains" " x"] ["words" "at-least" "lots"]
                                ["words" "at-least" "1x"] ["words" "at-most" "0"]]]
        (is (= :check (refused insert feed field op value)) [table field op value]))
      (is (= :foreign-key (refused insert 999 "title" "contains" "x")))
      (is (nil? (refused insert feed "title" "contains" "x")))
      (is (= :unique (refused insert feed "title" "contains" "x"))))
    (doseq [[k v] [["slider" "2.0"] ["slider" "x"] ["posts-per-feed" "0"] ["posts-per-feed" "2.5"]
                   ["threshold" "0.5"] ["share-token" ""]]]
      (is (= :check (refused "INSERT INTO settings VALUES (?, ?)" k v)) [k v]))
    (testing "deleting a feed leaves nothing behind"
      (is (nil? (refused "DELETE FROM feeds WHERE id = ?" feed)))
      (doseq [table ["feed_aliases" "posts" "post_bodies" "posts_fts" "rules" "dismissed_suggestions"]]
        (is (= [] (db/query *db* [(str "SELECT * FROM " table)])) table)))))

(deftest the-database-accepts-everything-the-app-can-say
  (let [{:keys [id]} (app/store-feed! *db* now "https://a.example.com/feed" {:title "A"} {})]
    (doseq [level (conj curate/levels "auto")]
      (is (= 1 (app/set-level! *db* now id level)) level))
    (doseq [bucket curate/buckets]
      (is (nil? (refused "UPDATE feeds SET bucket = ?" bucket)) bucket))
    (doseq [[field ops] @#'app/rule-ops, op ops, value ["1" "9999999"]]
      (is (:id (app/add-rule! *db* {:feed-id id :field field :op op :value value})) [field op value]))
    (doseq [[k {:keys [min max default]}] @#'app/setting-specs, v [min max default 0.00001 -1 1e9]]
      (app/set-setting! *db* k v)
      (is (<= min (k (app/settings *db*)) max) [k v]))))
