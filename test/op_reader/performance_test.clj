(ns op-reader.performance-test
  "The list views must stay quick with 300 blogs and 30,000 posts."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [next.jdbc :as jdbc]
            [op-reader.app :as app]
            [op-reader.db :as db]
            [op-reader.temp-db :refer [*db* call-with-db]]))

(use-fixtures :once call-with-db)

(def ^:private budget-ms 200)
(def ^:private hour 3600000)

(def ^:private words
  (vec (str/split "tide lantern ledger moss harbour compiler quill signal orchard kettle meridian ferry atlas cinder" #" ")))

(defn- fill!
  "Writes rows directly; sanitising 30,000 bodies is not what is measured."
  [db now]
  (let [body (str "<p>" (str/join " " (repeat 300 "filler")) "</p>")
        levels ["always" "batch" "bangers" "sometimes"]]
    (jdbc/with-transaction [tx db]
      (doseq [f (range 1 301)]
        (db/exec! tx ["INSERT INTO feeds (id, url, title, level, added_at, level_changed_at,
                         bucket_changed_at, last_published_at) VALUES (?, ?, ?, ?, 0, 0, 0, ?)"
                      f (str "https://f" f ".example.com/feed") (str "Blog " (words (mod f 14)) " " f)
                      (levels (mod f 4)) now])
        (doseq [n (range 100)
                :let [id (+ (* f 1000) n)
                      title (str (words (mod id 14)) " " (words (mod (quot id 7) 13)) " " n)
                      opened? (zero? (mod id 9))]]
          (db/exec! tx ["INSERT INTO posts (id, feed_id, guid, title, author, published_at, tags,
                           word_count, opened_at, read_fraction, rating)
                         VALUES (?, ?, ?, ?, 'A', ?, 'x', 300, ?, ?, ?)"
                        id f (str n) title (- now (* n 175 hour) (* f 60000))
                        (when opened? now) (if opened? 0.9 0.0) (if (zero? (mod id 27)) 1 0)])
          (db/exec! tx ["INSERT INTO post_bodies (post_id, content_html) VALUES (?, ?)" id body])
          (db/exec! tx ["INSERT INTO posts_fts (rowid, title, body) VALUES (?, ?, ?)"
                        id title "filler words for searching"]))))))

(defn- timed
  "Median of five runs, in milliseconds."
  [f]
  (nth (sort (repeatedly 5 #(let [start (System/nanoTime)]
                              (f)
                              (/ (- (System/nanoTime) start) 1e6))))
       2))

(deftest lists-are-quick
  (let [now (System/currentTimeMillis)]
    (fill! *db* now)
    (let [training (let [start (System/nanoTime)]
                     (app/menu *db* now)
                     (/ (- (System/nanoTime) start) 1e6))]
      (println (format "first menu, training the model: %.0f ms" training)))
    (doseq [[label f] [["menu" #(app/menu *db* now)]
                       ["shelves" #(app/shelves *db* now)]
                       ["picks" #(app/picks *db* now)]
                       ["search word" #(app/search *db* now "lantern")]
                       ["search letter" #(app/search *db* now "f")]]]
      (dotimes [_ 3] (f))
      (let [ms (timed f)]
        (println (format "%-14s %.0f ms" label ms))
        (is (< ms budget-ms) label)))))
