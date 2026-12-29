(ns roar.app
  "The facade the web layer calls. It never hands out unread counts.
   All times are epoch milliseconds and `now` is passed in."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [roar.curate :as curate]
            [roar.db :as db]
            [roar.fetch :as fetch]
            [roar.html :as html]
            [roar.model :as model]
            [roar.opml :as opml]
            [roar.time :as time])
  (:import (java.net URI)
           (java.security SecureRandom)
           (java.sql SQLException)
           (java.util Base64)))

(def ^:private day 86400000)

(def level-labels
  {"always" "always show immediately 🥇"
   "batch" "batch 'em up 🥈"
   "bangers" "bangers only 🥉"
   "sometimes" "sometimes foods"})

(defn- invalid [message]
  (ex-info message {:type :invalid}))

;; --- settings

(def ^:private setting-specs
  {:slider {:default 0.6 :min 0.0 :max 1.0 :coerce double}
   :posts-per-feed {:default 3 :min 1 :max 20 :coerce long}
   :threshold {:default 3.5 :min 1.0 :max 5.0 :coerce double}})

(defn- stored-setting [conn k]
  (:value (db/query-one conn ["SELECT value FROM settings WHERE key = ?" (name k)])))

(defn- settings* [conn]
  (into {}
        (for [[k {:keys [default coerce]}] setting-specs]
          [k (if-let [v (stored-setting conn k)] (coerce (parse-double v)) default)])))

(defn settings
  "The user's settings with defaults filled in."
  [db]
  (with-open [conn (jdbc/get-connection db)]
    (settings* conn)))

;; --- model cache

(defonce ^:private models (atom {}))

(defn- invalidate-model!
  "Marks the model out of date. After a :soft change (reading) the next pages may
   use it once more while its successor trains; a :hard one (a rating, a
   setting) is something the user expects to see at once."
  [db urgency]
  (swap! models (fn [cache]
                  (if (cache db)
                    (update-in cache [db :stale] #(if (= :hard %) :hard urgency))
                    cache))))

(def ^:private training-columns
  "SELECT p.feed_id, p.title, p.author, p.tags, p.word_count, p.rating, p.opened_at,
          p.read_fraction, p.published_at, f.added_at
   FROM posts p JOIN feeds f ON f.id = p.feed_id ")

(defn- tag-list [tags]
  (if (str/blank? tags) [] (str/split tags #"\n")))

(defn- train-model [db now]
  (with-open [conn (jdbc/get-connection db)]
    (let [{:keys [slider]} (settings* conn)
          signalled (db/query conn [(str training-columns
                                         "WHERE p.rating <> 0 OR p.opened_at IS NOT NULL")])
          ;; a cap keeps training quick when a big backlog goes unread
          ignored (db/query conn [(str training-columns
                                       "WHERE p.rating = 0 AND p.opened_at IS NULL
                                          AND f.deleted_at IS NULL
                                          AND p.published_at BETWEEN ? AND ?
                                          AND p.published_at > f.added_at
                                        ORDER BY p.published_at DESC LIMIT 4000")
                                  (- now (* 90 day)) (- now (* 14 day))])]
      (model/train
       (into []
             (mapcat (fn [row]
                       (model/examples-for (update row :tags tag-list)
                                           {:id (:feed-id row) :added-at (:added-at row)}
                                           slider now)))
             (concat signalled ignored))))))

(def ^:private no-model {:weights {}})

(defn- refreshed
  "The cache entry to use at `now`, with a new training lined up (not yet run)
   if the old one is out of date. Age alone creates implicit evidence, so a model
   also goes stale after an hour."
  [db now {:keys [training ready at stale] :as entry}]
  (let [done? (and entry (realized? training))
        expired? (and entry (not (< -1 (- now at) 3600000)))]
    (if (or (nil? entry) (= :hard stale) (and done? (or stale expired?)))
      (let [ready (if done? @training ready)]
        {:training (delay (try (train-model db now)
                               (catch Exception e
                                 (binding [*out* *err*]
                                   (println "Training the score model failed:" (ex-message e)))
                                 (or ready no-model))))
         :ready ready
         :wait? (or (nil? ready) (= :hard stale))
         :at now})
      entry)))

(defn- model-for
  "A model for this datasource. Training takes long enough to be felt, so it
   happens behind the previous model unless there is none, or the user just did
   something they expect to see. With `wait?` false it never blocks."
  [db now wait?]
  (let [[before after] (swap-vals! models (fn [cache] (assoc cache db (refreshed db now (cache db)))))
        {:keys [training ready] must-wait? :wait?} (after db)]
    (cond
      (realized? training) @training
      (and wait? must-wait?) @training
      :else (do (when-not (identical? training (:training (before db)))
                  (future @training))
                (or ready no-model)))))

;; --- rows to maps

(defn- host [url]
  (try (some-> (.getHost (URI. url)) (str/replace #"^www\." ""))
       (catch Exception _ nil)))

(defn- feed-map [row]
  {:id (:id row)
   :url (:url row)
   :site-url (:site-url row)
   :title (or (not-empty (:custom-title row)) (not-empty (:title row)) (host (:url row)) (:url row))
   :description (:description row)
   :level (:level row)
   :level-source (:level-source row)
   :bucket (:bucket row)
   :added-at (:added-at row)
   :last-published-at (:last-published-at row)
   :last-error (:last-error row)})

(defn- rule-map [row]
  (select-keys row [:id :feed-id :field :op :value]))

(defn- all-rules [conn]
  (mapv rule-map (db/query conn ["SELECT * FROM rules ORDER BY id"])))

(defn- context
  "Everything needed to turn post rows into posts. The model is only looked up
   if a post is actually scored; see model-for about `wait?`."
  ([db conn now] (context db conn now true))
  ([db conn now wait?]
   (let [rules (group-by :feed-id (all-rules conn))
         everywhere (get rules nil [])]
     (merge (settings* conn)
            {:rules-for (fn [feed-id] (into everywhere (get rules feed-id)))
             :boundary (curate/batch-boundary now)
             :model (delay (model-for db now wait?))}))))

(def ^:private post-columns
  "p.id, p.feed_id, p.url, p.title, p.author, p.published_at, p.tags, p.word_count,
   p.opened_at, p.read_fraction, p.position, p.rating")

(defn- score-of [{:keys [model]} row tags feed]
  (if (empty? (:weights @model))
    3.5
    (model/score @model (assoc row :tags tags) feed)))

(defn- post-map
  "A post as the web layer sees it, judged against `feed`'s level and rules."
  [{:keys [rules-for threshold boundary] :as ctx} feed row]
  (let [tags (tag-list (:tags row))
        post {:id (:id row)
              :feed-id (:feed-id row)
              :feed-title (:title feed)
              :url (:url row)
              :title (:title row)
              :author (:author row)
              :published-at (:published-at row)
              :tags tags
              :word-count (:word-count row)
              :opened-at (:opened-at row)
              :read-fraction (double (:read-fraction row))
              :position (:position row)
              :rating (:rating row)
              :score (score-of ctx row tags feed)}]
    (assoc post :hidden-reason
           (curate/hidden-reason {:level (:level feed)
                                  :rules (rules-for (:id feed))
                                  :threshold threshold
                                  :boundary boundary}
                                 post))))

(defn- active-feeds [conn]
  (mapv feed-map (db/query conn ["SELECT * FROM feed_details WHERE deleted_at IS NULL ORDER BY id"])))

(defn- feed-by-id [conn id]
  (some-> (db/query-one conn ["SELECT * FROM feed_details WHERE id = ?" id]) feed-map))

(defn- recent-rows
  "The newest `n` posts of every subscribed feed, newest first, by feed id."
  [conn n]
  (group-by :feed-id
            (db/query conn [(str "SELECT * FROM (SELECT " post-columns ",
                                    row_number() OVER (PARTITION BY p.feed_id
                                                       ORDER BY p.published_at DESC, p.id DESC) AS rn
                                  FROM posts p JOIN feeds f ON f.id = p.feed_id
                                  WHERE f.deleted_at IS NULL)
                                  WHERE rn <= ? ORDER BY feed_id, rn")
                            n])))

(defn- by-title [feeds]
  (sort-by (comp str/lower-case :title) feeds))

;; --- views

(def ^:private menu-history
  "Rows per feed the Menu reads at first, enough for nearly every blog."
  50)

(def ^:private older-batch 200)

(defn- older-rows
  "A feed's rows beyond the first `offset`, newest first, read in batches only as
   far as they are consumed."
  [conn feed-id offset]
  (lazy-seq
   (let [batch (db/query conn [(str "SELECT " post-columns " FROM posts p WHERE p.feed_id = ?
                                     ORDER BY p.published_at DESC, p.id DESC LIMIT ? OFFSET ?")
                               feed-id older-batch offset])]
     (concat batch (when (= older-batch (count batch))
                     (older-rows conn feed-id (+ offset older-batch)))))))

(defn- menu-rows
  "The rows to search for visible posts: the recent ones and, when a filtered
   busy blog needs it, everything before them."
  [conn {:keys [id level]} recent]
  (if (and (= menu-history (count recent)) (not= "sometimes" level))
    (concat recent (older-rows conn id menu-history))
    recent))

(defn menu
  "Blogs by newest visible post, each with its latest visible posts."
  [db now]
  (with-open [conn (jdbc/get-connection db)]
    (let [ctx (context db conn now)
          rows (recent-rows conn menu-history)]
      (->> (active-feeds conn)
           (keep (fn [feed]
                   (let [posts (into []
                                     (comp (map #(post-map ctx feed %))
                                           (remove :hidden-reason)
                                           (take (:posts-per-feed ctx)))
                                     (menu-rows conn feed (rows (:id feed))))]
                     (when (seq posts)
                       {:feed feed :posts posts}))))
           (sort-by #(- (:published-at (first (:posts %)))))
           vec))))

(def ^:private pick-score
  "Comfortably above neutral: \"we think you'd like\" needs some evidence."
  4.0)

(defn- mark
  "The corner mark of a shelf tile: orange (:pick) beats green (:new)."
  [{:keys [rules-for] :as ctx} now feed rows]
  (let [rules (rules-for (:id feed))
        liked? (fn [row]
                 (let [tags (tag-list (:tags row))]
                   (and (>= (score-of ctx row tags feed) pick-score)
                        (not-any? #(curate/rule-reason % (assoc row :tags tags)) rules))))
        candidates (->> rows
                        (filter #(and (nil? (:opened-at %))
                                      (not= -1 (:rating %))
                                      (>= (:published-at %) (- now (* 30 day)))))
                        (take 10))]
    (cond
      (some liked? candidates) :pick
      (>= (or (:last-published-at feed) 0) (- now (* 7 day))) :new)))

(defn shelves
  "The four buckets, always all of them, blogs alphabetical."
  [db now]
  (with-open [conn (jdbc/get-connection db)]
    (let [ctx (context db conn now)
          rows (recent-rows conn 20)
          feeds (group-by :bucket (by-title (active-feeds conn)))]
      (vec (for [bucket curate/buckets]
             {:bucket bucket
              :feeds (vec (for [feed (feeds bucket)
                                :let [own (rows (:id feed))]]
                            (assoc feed
                                   :mark (mark ctx now feed own)
                                   :posts (mapv #(post-map ctx feed %) (take 5 own)))))})))))

(defn picks
  "At most five unopened recent posts, one per blog, best score first."
  [db now]
  (with-open [conn (jdbc/get-connection db)]
    (let [ctx (context db conn now)
          feeds (into {} (map (juxt :id identity)) (active-feeds conn))
          rows (db/query conn [(str "SELECT " post-columns " FROM posts p
                                     WHERE p.published_at >= ? AND p.opened_at IS NULL
                                       AND p.rating <> -1")
                               (- now (* 30 day))])
          best-first (juxt (comp - :score) (comp - :published-at))]
      (->> rows
           (keep (fn [row]
                   (when-let [feed (feeds (:feed-id row))]
                     (let [post (post-map ctx feed row)]
                       (when-not (:hidden-reason post) post)))))
           (sort-by best-first)
           (reduce (fn [picked post]
                     (cond
                       (= 5 (count picked)) (reduced picked)
                       (some #(= (:feed-id post) (:feed-id %)) picked) picked
                       :else (conj picked post)))
                   [])))))

(defn levels
  "Every subscription by level, all four levels always present."
  [db]
  (with-open [conn (jdbc/get-connection db)]
    (let [feeds (group-by :level (by-title (active-feeds conn)))]
      (vec (for [level curate/levels]
             {:level level :label (level-labels level) :feeds (vec (feeds level))})))))

(defn feed-page
  "All of one blog's posts, split into visible and filtered, or nil. Rules
   include the ones that apply to every feed."
  [db now feed-id]
  (with-open [conn (jdbc/get-connection db)]
    (when-let [feed (some-> (db/query-one conn ["SELECT * FROM feed_details
                                                WHERE id = ? AND deleted_at IS NULL" feed-id])
                            feed-map)]
      (let [ctx (context db conn now)
            posts (mapv #(post-map ctx feed %)
                        (db/query conn [(str "SELECT " post-columns " FROM posts p
                                              WHERE p.feed_id = ?
                                              ORDER BY p.published_at DESC, p.id DESC")
                                        feed-id]))]
        {:feed feed
         :visible (vec (remove :hidden-reason posts))
         :filtered (vec (filter :hidden-reason posts))
         :rules ((:rules-for ctx) feed-id)
         :tags (->> (mapcat :tags posts)
                    frequencies
                    (sort-by (juxt (comp - val) key))
                    (mapv key))}))))

(defn post
  "One post with its stored (sanitised) :content-html, or nil. The reader page
   passes it through html/render."
  [db now post-id]
  (with-open [conn (jdbc/get-connection db)]
    (when-let [row (db/query-one conn [(str "SELECT " post-columns ", b.content_html
                                             FROM posts p JOIN post_bodies b ON b.post_id = p.id
                                             WHERE p.id = ?")
                                       post-id])]
      (let [feed (feed-by-id conn (:feed-id row))
            ;; the reader shows no score, so only a level that hides by it waits
            ctx (context db conn now (= "bangers" (:level feed)))]
        (assoc (post-map ctx feed row) :content-html (:content-html row))))))

;; --- reading signals

(defn open-post!
  "Records the first time a post was opened."
  [db now post-id]
  (when (pos? (db/exec! db ["UPDATE posts SET opened_at = ? WHERE id = ? AND opened_at IS NULL"
                            now post-id]))
    (invalidate-model! db :soft)))

(defn- reading-class
  "What the model can learn from a read fraction."
  [fraction]
  (cond (>= fraction 0.5) :read (< fraction 0.15) :skimmed :else :partial))

(defn progress!
  "Keeps the furthest fraction read and the latest position."
  [db now post-id {:keys [fraction position]}]
  (open-post! db now post-id)
  (when-let [{:keys [read-fraction]}
             (db/query-one db ["SELECT read_fraction FROM posts WHERE id = ?" post-id])]
    (let [furthest (max (double read-fraction) (min 1.0 (max 0.0 (double (or fraction 0)))))]
      (db/exec! db ["UPDATE posts SET read_fraction = max(read_fraction, ?),
                       position = coalesce(?, position) WHERE id = ?"
                    furthest position post-id])
      (when (not= (reading-class read-fraction) (reading-class furthest))
        (invalidate-model! db :soft)))))

(defn- suggestion-for [conn post-id]
  (when-let [{:keys [feed-id]} (db/query-one conn ["SELECT feed_id FROM posts WHERE id = ?" post-id])]
    (let [posts (mapv #(update % :tags tag-list)
                      (db/query conn ["SELECT id, title, author, tags, word_count, rating
                                       FROM posts WHERE feed_id = ?" feed-id]))
          current (first (filter #(= post-id (:id %)) posts))
          known (db/query conn ["SELECT field, op, value FROM rules
                                 WHERE feed_id = ? OR feed_id IS NULL
                                 UNION ALL
                                 SELECT field, op, value FROM dismissed_suggestions
                                 WHERE feed_id = ?" feed-id feed-id])]
      (curate/suggest-rule (feed-by-id conn feed-id) posts current known))))

(defn rate!
  "Sets -1, 0 or 1. A ☹ may return a filter worth offering."
  [db now post-id rating]
  (when-not (contains? #{-1 0 1} rating)
    (throw (invalid "A rating is -1, 0 or 1.")))
  (db/exec! db ["UPDATE posts SET rating = ? WHERE id = ?" rating post-id])
  (invalidate-model! db :hard)
  ;; start training now, so that the next page has little or nothing to wait for
  (model-for db now false)
  (when (= -1 rating)
    (with-open [conn (jdbc/get-connection db)]
      (suggestion-for conn post-id))))

(defn- named? [x]
  (or (string? x) (keyword? x)))

(defn- scalar? [x]
  (or (string? x) (number? x)))

;; --- rules

(def ^:private rule-ops
  {"title" #{"contains"} "tags" #{"contains"} "author" #{"contains"} "words" #{"at-least" "at-most"}})

(defn- valid-rule
  "The rule with string field, op and trimmed value, or an :invalid error."
  [{:keys [feed-id field op value]}]
  (let [field (when (named? field) (name field))
        op (when (named? op) (name op))
        value (if (scalar? value) (str/trim (str value)) "")]
    (when-not (or (nil? feed-id) (integer? feed-id))
      (throw (invalid "There's no such blog.")))
    (when-not (get rule-ops field)
      (throw (invalid "Choose title, tags, author or words.")))
    (when-not ((rule-ops field) op)
      (throw (invalid "That comparison doesn't work for this field.")))
    (when (str/blank? value)
      (throw (invalid "Type something to filter on.")))
    (when (and (= field "words") (not (re-matches #"[1-9]\d{0,6}" value)))
      (throw (invalid "The number of words must be a whole number above zero.")))
    {:feed-id feed-id :field field :op op :value value}))

(defn- rule-by-id [conn id]
  (some-> (db/query-one conn ["SELECT * FROM rules WHERE id = ?" id]) rule-map))

(defn- write-rule!
  "Runs a write of a rule or suggestion. That the feed exists and the rule is
   not a repeat is for the database to say; this puts it in words."
  [conn sql-params]
  (try
    (db/exec! conn sql-params)
    (catch SQLException e
      (throw (case (db/violation e)
               :foreign-key (invalid "There's no such blog.")
               :unique (invalid "There's already a filter like that.")
               e)))))

(defn add-rule!
  "Validates and stores a rule; a repeat returns the existing one."
  [db rule]
  (let [{:keys [feed-id field op value]} (valid-rule rule)]
    (jdbc/with-transaction [tx db]
      (write-rule! tx ["INSERT INTO rules (feed_id, field, op, value) VALUES (?, ?, ?, ?)
                        ON CONFLICT DO NOTHING" feed-id field op value])
      (rule-map (db/query-one tx ["SELECT * FROM rules WHERE feed_id IS ? AND field = ?
                                     AND op = ? AND value = ?" feed-id field op value])))))

(defn update-rule!
  "Changes a rule's comparison or value, unless that would repeat another."
  [db id changes]
  (jdbc/with-transaction [tx db]
    (let [old (or (rule-by-id tx id) (throw (invalid "That rule is gone.")))
          {:keys [op value]} (valid-rule (merge old (select-keys changes [:op :value])))]
      (write-rule! tx ["UPDATE rules SET op = ?, value = ? WHERE id = ?" op value id])
      (assoc old :op op :value value))))

(defn delete-rule!
  "Removes a rule; hidden posts reappear at once."
  [db id]
  (db/exec! db ["DELETE FROM rules WHERE id = ?" id]))

(defn dismiss-suggestion!
  "Remembers a refused suggestion for good."
  [db suggestion]
  (when-not (integer? (:feed-id suggestion))
    (throw (invalid "That suggestion is incomplete.")))
  (let [{:keys [feed-id field op value]} (valid-rule suggestion)]
    (write-rule! db ["INSERT INTO dismissed_suggestions (feed_id, field, op, value)
                      VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING" feed-id field op value])))

;; --- subscriptions

(defn set-level!
  "A level chosen by the user sticks; \"auto\" hands control back."
  [db now feed-id level]
  (cond
    (= level "auto")
    (db/exec! db ["UPDATE feeds SET level_source = 'auto', level_changed_at = ?,
                     level = CASE level WHEN 'sometimes' THEN 'bangers' ELSE level END
                   WHERE id = ?" now feed-id])

    (some #{level} curate/levels)
    (db/exec! db ["UPDATE feeds SET level = ?, level_source = 'user', level_changed_at = ?
                   WHERE id = ?" level now feed-id])

    :else (throw (invalid "There's no such level."))))

(defn rename-feed!
  "A blank title goes back to the feed's own."
  [db feed-id title]
  (db/exec! db ["UPDATE feeds SET custom_title = ? WHERE id = ?"
                (not-empty (str/trim (str title))) feed-id]))

(defn unsubscribe!
  "Soft delete, so that everything can be undone."
  [db feed-id]
  (db/exec! db ["UPDATE feeds SET deleted_at = ? WHERE id = ?" (System/currentTimeMillis) feed-id])
  (invalidate-model! db :soft))

(defn resubscribe!
  "Undoes unsubscribe!, with all reading history."
  [db feed-id]
  (db/exec! db ["UPDATE feeds SET deleted_at = NULL WHERE id = ?" feed-id])
  (invalidate-model! db :soft))

(defn- url-key
  "What makes two addresses the same feed: scheme, www, a trailing slash and
   letter case of the host do not."
  [url]
  (try
    (let [uri (URI. (str/trim url))
          port (.getPort uri)]
      (str (str/replace (str/lower-case (.getHost uri)) #"^www\." "")
           (when-not (contains? #{-1 80 443} port) (str ":" port))
           (str/replace (or (.getRawPath uri) "") #"/+$" "")
           (when-let [q (.getRawQuery uri)] (str "?" q))))
    (catch Exception _ (str/trim url))))

(defn- with-scheme [input]
  (let [input (str/replace (str/trim (str input)) #"(?i)^feed:(//)?" "")]
    (if (or (str/blank? input) (re-find #"(?i)^https?://" input))
      input
      (str "https://" input))))

(defn- known-feed
  "The id of the feed known by this address, subscribed or not."
  [conn url]
  (:feed-id (db/query-one conn ["SELECT feed_id FROM feed_aliases WHERE url_key = ?" (url-key url)])))

(defn- add-alias! [conn url feed-id]
  (db/exec! conn ["INSERT INTO feed_aliases (url_key, feed_id) VALUES (?, ?)
                   ON CONFLICT DO NOTHING"
                  (url-key url) feed-id]))

(defn- insert-feed! [conn now url title site-url]
  (let [{:keys [id]} (db/query-one conn ["INSERT INTO feeds (url, title, site_url, added_at,
                                            level_changed_at, bucket_changed_at)
                                          VALUES (?, ?, ?, ?, ?, ?) RETURNING id"
                                         url title site-url now now now])]
    (add-alias! conn url id)
    id))

(defn- prepare-post
  "A parsed post ready to store: sanitised, counted and dated."
  [now base {:keys [guid url title author published-at content-html tags]}]
  (let [content (html/sanitize content-html (or url base))
        title (if (str/blank? title) "(untitled)" (str/trim title))
        tags (str/join "\n" (into [] (comp (map #(str/trim (str/replace % #"\s+" " ")))
                                           (remove str/blank?)
                                           (distinct))
                                  tags))]
    {:guid (or (not-empty guid) url title)
     :url url
     :title title
     :author (not-empty author)
     :published-at (min now (or published-at now))
     :tags tags
     :content content
     :text (html/text content)
     :word-count (html/word-count content)}))

(defn- url-date
  "The date blogs often put in a post's address."
  [url]
  (when-let [[_ y m d] (re-find #"/((?:19|20)\d\d)/(\d\d)/(\d\d)(?![^/.?#-])" (str url))]
    (time/parse-date (str y "-" m "-" d))))

(defn- estimated-date
  "A date for a post that states none, or nil for \"it is new\". On a first import
   the posts are an archive, so they are spaced a week apart back from the
   feed's own date, `position` counting from the top of the feed."
  [now {:keys [url]} first-import? updated-at position]
  (or (url-date url)
      (when first-import?
        (- (min now (or updated-at now)) (* (inc position) 7 day)))))

(defn- source-hash [post]
  (str (hash ((juxt :url :title :author :tags :content-html) post))))

(defn- save-post!
  "Inserts or refreshes one post. Reading state, rating and publication date
   of a known post are never touched."
  [conn feed-id post source]
  (let [{:keys [guid url title author published-at tags content text word-count]} post
        {:keys [id]} (db/query-one
                      conn
                      ["INSERT INTO posts (feed_id, guid, url, title, author, published_at, tags,
                                           word_count, source_hash)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (feed_id, guid) DO UPDATE SET url = excluded.url,
                          title = excluded.title, author = excluded.author, tags = excluded.tags,
                          word_count = excluded.word_count, source_hash = excluded.source_hash
                        RETURNING id"
                       feed-id guid url title author published-at tags word-count source])]
    (db/exec! conn ["INSERT INTO post_bodies (post_id, content_html) VALUES (?, ?)
                     ON CONFLICT (post_id) DO UPDATE SET content_html = excluded.content_html"
                    id content])
    (db/exec! conn ["DELETE FROM posts_fts WHERE rowid = ?" id])
    (db/exec! conn ["INSERT INTO posts_fts (rowid, title, body) VALUES (?, ?, ?)" id title text])))

(defn store-fetched!
  "Saves a parsed document into an existing feed. Used by refresh, which knows
   the feed even when the address has since moved."
  [db now feed-id parsed {:keys [etag last-modified url]}]
  (let [seen (into {} (map (juxt :guid :source-hash))
                   (db/query db ["SELECT guid, source_hash FROM posts WHERE feed_id = ?" feed-id]))
        base (or (:site-url parsed)
                 (:url (db/query-one db ["SELECT url FROM feeds WHERE id = ?" feed-id])))
        ;; reversed, so that among equal dates the top of the feed counts as newest
        changed (vec (for [[position raw] (reverse (map-indexed vector (:posts parsed)))
                           :let [guid (or (not-empty (:guid raw)) (:url raw) (:title raw))
                                 source (source-hash raw)]
                           :when (not= source (seen guid))
                           :let [published (or (:published-at raw)
                                               (estimated-date now raw (empty? seen)
                                                               (:updated-at parsed) position))]]
                       [(prepare-post now base (assoc raw :guid guid :published-at published))
                        source]))]
    (jdbc/with-transaction [tx db]
      (db/exec! tx ["UPDATE feeds SET title = coalesce(?, title), site_url = coalesce(?, site_url),
                       description = coalesce(?, description), etag = ?, last_modified = ?,
                       last_error = NULL WHERE id = ?"
                    (not-empty (:title parsed)) (:site-url parsed) (:description parsed)
                    etag last-modified feed-id])
      (when url (add-alias! tx url feed-id))
      (doseq [[post source] changed]
        (save-post! tx feed-id post source)))))

(defn store-feed!
  "Subscribes to (or restores) the feed at `feed-url` and saves its posts,
   without touching the network."
  [db now feed-url parsed caching]
  (let [id (jdbc/with-transaction [tx db]
             (if-let [id (known-feed tx feed-url)]
               (do (db/exec! tx ["UPDATE feeds SET deleted_at = NULL WHERE id = ?" id])
                   id)
               (insert-feed! tx now feed-url (:title parsed) (:site-url parsed))))]
    (store-fetched! db now id parsed (dissoc caching :url))
    (with-open [conn (jdbc/get-connection db)]
      (feed-by-id conn id))))

(defn- restore-known
  "If the address is already known, makes sure it is subscribed and reports it."
  [db url]
  (with-open [conn (jdbc/get-connection db)]
    (when-let [id (known-feed conn url)]
      (let [restored (pos? (db/exec! conn ["UPDATE feeds SET deleted_at = NULL
                                            WHERE id = ? AND deleted_at IS NOT NULL" id]))]
        (when restored (invalidate-model! db :soft))
        {:feed (feed-by-id conn id) :new? restored}))))

(defn subscribe!
  "Finds and subscribes to the feed behind any address the user gives. Asking
   twice never duplicates."
  [db now input]
  (let [address (with-scheme input)]
    (when (str/blank? address)
      (throw (invalid "Paste a blog's address first.")))
    (or (restore-known db address)
        (let [{:keys [url parsed etag last-modified]} (fetch/find-feed address)
              result (or (restore-known db url)
                         {:feed (store-feed! db now url parsed
                                             {:etag etag :last-modified last-modified})
                          :new? true})]
          (add-alias! db address (:id (:feed result)))
          result))))

;; --- refresh support

(defn refreshable-feeds
  "What the refresh loop needs to poll each subscribed feed."
  [db]
  (db/query db ["SELECT id, url, etag, last_modified FROM feeds WHERE deleted_at IS NULL"]))

(defn record-fetch!
  "Notes how the last poll went; nil means fine."
  [db feed-id error]
  (db/exec! db ["UPDATE feeds SET last_error = ? WHERE id = ?" error feed-id]))

(defn unfetched-feeds
  "Like refreshable-feeds, for those never polled: fresh from an import."
  [db]
  (db/query db ["SELECT id, url, etag, last_modified FROM feed_details WHERE deleted_at IS NULL
                   AND last_published_at IS NULL AND last_error IS NULL"]))

;; --- search

(defn- directory []
  (if-let [resource (io/resource "directory.edn")]
    (edn/read-string (slurp resource))
    []))

(defn- blog-rank
  "0 title prefix, 1 word or domain prefix, 2 contains, nil no match."
  [q {:keys [title url site-url]}]
  (let [title (str/lower-case (str title))
        domains (keep #(some-> % host str/lower-case) [site-url url])]
    (cond
      (str/starts-with? title q) 0
      (some #(str/starts-with? % q) (concat (str/split title #"[^\p{L}\p{N}]+") domains)) 1
      (str/includes? title q) 2)))

(defn- matching-blogs [q blogs]
  (->> blogs
       (keep (fn [blog]
               (when-let [rank (blog-rank q blog)]
                 [[rank (str/lower-case (str (:title blog)))] blog])))
       (sort-by first)
       (mapv second)))

(defn- fts-query
  "Each word as a quoted prefix, so that no input is FTS syntax."
  [q]
  (some->> (re-seq #"[\p{L}\p{N}]+" q)
           (map #(str "\"" % "\"*"))
           (str/join " ")))

(defn search
  "Blogs by prefix first, then posts, then blogs from the directory."
  [db now q]
  (let [q (str/lower-case (str/trim (str q)))]
    (if (str/blank? q)
      {:feeds [] :posts [] :directory []}
      (with-open [conn (jdbc/get-connection db)]
        (let [ctx (context db conn now)
              feeds (active-feeds conn)
              by-id (into {} (map (juxt :id identity)) feeds)
              match (fts-query q)
              rows (when match
                     (db/query conn [(str "SELECT " post-columns "
                                           FROM posts_fts
                                           JOIN posts p ON p.id = posts_fts.rowid
                                           JOIN feeds f ON f.id = p.feed_id
                                           WHERE posts_fts MATCH ? AND f.deleted_at IS NULL
                                           ORDER BY bm25(posts_fts, 10.0, 1.0), p.published_at DESC
                                           LIMIT 20")
                                     match]))
              subscribed (into #{} (comp (mapcat (juxt :url :site-url)) (keep identity) (map url-key))
                               feeds)]
          {:feeds (matching-blogs q feeds)
           :posts (mapv #(post-map ctx (by-id (:feed-id %)) %) rows)
           :directory (->> (directory)
                           (remove #(some (comp subscribed url-key) (keep % [:url :site-url])))
                           (matching-blogs q))})))))

;; --- settings, sharing, OPML

(defn set-setting!
  "Stores a setting, clamped to its range."
  [db k v]
  (let [k (keyword k)
        {:keys [min max coerce]} (or (setting-specs k) (throw (invalid "There's no such setting.")))
        n (if (number? v) (double v) (parse-double (str/trim (str v))))]
    (when-not (and n (Double/isFinite n))
      (throw (invalid "That needs to be a number.")))
    (db/exec! db ["INSERT INTO settings (key, value) VALUES (?, ?)
                   ON CONFLICT (key) DO UPDATE SET value = excluded.value"
                  (name k)
                  (str (coerce (clojure.core/max min (clojure.core/min max n))))])
    (invalidate-model! db :hard)))

(defn share-token
  "The secret in the share target and bookmarklet, created on first use."
  [db]
  (let [bytes (byte-array 24)]
    (.nextBytes (SecureRandom.) bytes)
    (db/exec! db ["INSERT INTO settings (key, value) VALUES ('share-token', ?)
                   ON CONFLICT DO NOTHING"
                  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes)])
    (:value (db/query-one db ["SELECT value FROM settings WHERE key = 'share-token'"]))))

(defn import-opml!
  "Adds the feeds of an OPML file without fetching them; refresh fills them in."
  [db now s]
  (reduce (fn [result {:keys [url title]}]
            (if-not (and (re-find #"(?i)^https?://" url) (host url))
              (update result :failed inc)
              (jdbc/with-transaction [tx db]
                (if-let [id (known-feed tx url)]
                  (if (pos? (db/exec! tx ["UPDATE feeds SET deleted_at = NULL
                                           WHERE id = ? AND deleted_at IS NOT NULL" id]))
                    (update result :added inc)
                    result)
                  (do (insert-feed! tx now url title nil)
                      (update result :added inc))))))
          {:added 0 :failed 0}
          (opml/parse s)))

(defn export-opml
  "Every subscription as OPML."
  [db]
  (with-open [conn (jdbc/get-connection db)]
    (opml/emit (by-title (active-feeds conn)))))

;; --- slow drift

(defn- reading-stats
  "Per feed, what has been published and really read lately."
  [conn now]
  (let [read "(p.opened_at IS NOT NULL AND p.rating <> -1 AND (p.read_fraction >= 0.5 OR p.rating = 1))"]
    (into {}
          (map (juxt :feed-id identity))
          (db/query conn [(str "SELECT p.feed_id,
                                  sum(p.published_at >= ?) AS published_90,
                                  sum(" read " AND p.opened_at >= ?) AS read_90,
                                  sum(" read " AND p.opened_at >= ?) AS read_180,
                                  sum(" read ") AS read_ever,
                                  sum(p.published_at >= ? AND p.published_at > f.added_at) AS published_60,
                                  sum(" read " AND p.published_at >= ? AND p.published_at > f.added_at) AS read_60
                                FROM posts p JOIN feeds f ON f.id = p.feed_id
                                GROUP BY p.feed_id")
                          (- now (* 90 day)) (- now (* 90 day)) (- now (* 180 day))
                          (- now (* 60 day)) (- now (* 60 day))]))))

(def ^:private no-reading
  {:published-90 0 :read-90 0 :read-180 0 :read-ever 0 :published-60 0 :read-60 0})

(defn tidy!
  "Moves shelf buckets and automatic levels, slowly. Levels stay put while
   nothing at all is being read: that says nothing about any one blog."
  [db now]
  (jdbc/with-transaction [tx db]
    (let [stats (reading-stats tx now)
          reading? (some #(pos? (:read-60 %)) (vals stats))]
      (doseq [row (db/query tx ["SELECT * FROM feeds WHERE deleted_at IS NULL"])
              :let [own (get stats (:id row) no-reading)
                    bucket (curate/next-bucket row own now)
                    level (if reading? (curate/auto-level row own now) (:level row))]]
        (when (not= bucket (:bucket row))
          (db/exec! tx ["UPDATE feeds SET bucket = ?, bucket_changed_at = ? WHERE id = ?"
                        bucket now (:id row)]))
        (when (not= level (:level row))
          (db/exec! tx ["UPDATE feeds SET level = ?, level_changed_at = ? WHERE id = ?"
                        level now (:id row)]))))))
