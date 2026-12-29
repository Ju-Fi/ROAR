(ns op-reader.curate
  "The pure decisions: what is hidden and why, how buckets and levels drift,
   and which filter to suggest."
  (:require [clojure.string :as str]
            [op-reader.model :as model])
  (:import (java.time DayOfWeek Instant ZoneId)
           (java.time.temporal TemporalAdjusters)
           (java.util.regex Pattern)))

(def levels ["always" "batch" "bangers" "sometimes"])
(def buckets ["special friends" "occasional reads" "deep cuts" "fond memories"])

(def ^:private day 86400000)
(def ^:private settle-ms
  "How long a feed stays put between algorithmic moves."
  (* 14 day))

(def ^:private phrase-pattern
  (memoize (fn [phrase]
             (Pattern/compile (str "(?<![\\p{L}\\p{N}])" (Pattern/quote phrase) "(?![\\p{L}\\p{N}])")
                              (bit-or Pattern/CASE_INSENSITIVE Pattern/UNICODE_CASE)))))

(defn- same-text? [a b]
  (.equalsIgnoreCase (str a) (str b)))

(defn rule-reason
  "Why `rule` hides `post`, in words the reader can act on, or nil."
  [{:keys [field op value]} {:keys [title tags author word-count]}]
  (case [field op]
    ["title" "contains"] (when (re-find (phrase-pattern value) (or title ""))
                           (str "“" value "” ∈ title"))
    ["tags" "contains"] (when (some #(same-text? % value) tags)
                          (str value " ∈ tags"))
    ["author" "contains"] (when (and author (str/includes? (str/lower-case author)
                                                          (str/lower-case value)))
                            (str "“" value "” ∈ author"))
    ["words" "at-least"] (let [n (parse-long value)]
                           (when (< (or word-count 0) n)
                             (str "number of words = " (or word-count 0) " < " n)))
    ["words" "at-most"] (let [n (parse-long value)]
                          (when (> (or word-count 0) n)
                            (str "number of words = " word-count " > " n)))
    nil))

(defn batch-boundary
  "The latest Sunday 00:00 local time at or before `now`."
  (^long [now] (batch-boundary now (ZoneId/systemDefault)))
  (^long [now ^ZoneId zone]
   (-> (Instant/ofEpochMilli now)
       (.atZone zone)
       (.toLocalDate)
       (.with (TemporalAdjusters/previousOrSame DayOfWeek/SUNDAY))
       (.atStartOfDay zone)
       (.toInstant)
       (.toEpochMilli))))

(defn- format-score [x]
  (String/format java.util.Locale/ROOT "%.2f" (object-array [(double x)])))

(defn hidden-reason
  "nil when the post may appear on the Menu, otherwise {:kind :text :rule-id}.
   `ctx` has :level, :rules (those applying to this feed), :threshold and
   :boundary. Rules come first because the user wrote them. An opened post is
   never taken away again by the score or the weekly batch."
  [{:keys [level rules threshold boundary]} post]
  (or (some (fn [rule]
              (when-let [text (rule-reason rule post)]
                {:kind :rule :text text :rule-id (:id rule)}))
            rules)
      (case level
        "sometimes" {:kind :level :text "sometimes foods" :rule-id nil}
        "batch" (when (and (not (:opened-at post)) (>= (:published-at post) boundary))
                  {:kind :batch :text "waiting for Sunday's batch" :rule-id nil})
        "bangers" (when (and (not (:opened-at post)) (< (:score post) threshold))
                    {:kind :score
                     :text (str "predicted score = " (format-score (:score post))
                                " < " (str/replace (format-score threshold) #"\.?0+$" ""))
                     :rule-id nil})
        nil)))

(defn reading-bucket
  "Where a feed belongs given how much it is really read. Stats:
   :published-90 and :read-90 (posts from the last 90 days), :read-180 and
   :read-ever."
  [{:keys [published-90 read-90 read-180 read-ever]}]
  (let [ratio (/ (double read-90) (max 1 published-90))]
    (cond
      (and (>= read-90 3) (>= ratio 0.5)) "special friends"
      (and (pos? read-90) (>= ratio 0.1)) "occasional reads"
      (and (zero? read-180) (>= read-ever 3)) "fond memories"
      :else "deep cuts")))

(defn step
  "One position from `current` towards `target` within `order`."
  [order current target]
  (let [i (.indexOf ^java.util.List order current)
        j (.indexOf ^java.util.List order target)]
    (if (or (neg? i) (neg? j))
      current
      (nth order (+ i (compare j i))))))

(defn- settled?
  "Old enough, and long enough since the last move."
  [now added-at changed-at]
  (and (>= (- now added-at) settle-ms)
       (>= (- now (or changed-at added-at)) settle-ms)))

(defn next-bucket
  "The bucket after at most one slow step."
  [{:keys [bucket added-at bucket-changed-at]} stats now]
  (if (settled? now added-at bucket-changed-at)
    (step buckets bucket (reading-bucket stats))
    bucket))

(defn auto-level
  "The level an \"auto\" feed should have now: at most one step, rarely, and
   never as far as sometimes foods. Stats :published-60 and :read-60 count
   posts that arrived after subscribing; too few posts means no opinion."
  [{:keys [level level-source added-at level-changed-at]} {:keys [published-60 read-60]} now]
  (if (and (= level-source "auto")
           (not= level "sometimes")
           (>= published-60 5)
           (settled? now added-at level-changed-at))
    (let [ratio (/ (double read-60) published-60)
          target (cond (>= ratio 0.4) "always" (>= ratio 0.15) "batch" :else "bangers")]
      (step levels level target))
    level))

;; --- suggested rules

(defn- title-phrases
  "Every 1-3 word stretch of the title that could be worth filtering, as
   [words text] with the original spelling."
  [title]
  (let [title (or title "")
        matcher (re-matcher #"[\p{L}\p{N}]+(?:['’][\p{L}\p{N}]+)*" title)
        spans (loop [acc []]
                (if (.find matcher)
                  (recur (conj acc [(.start matcher) (.end matcher) (str/lower-case (.group matcher))]))
                  acc))]
    (for [n [3 2 1]
          run (partition n 1 spans)
          :let [[start _ head] (first run)
                [_ end tail] (last run)]
          :when (not (or (model/stopwords head) (model/stopwords tail)))]
      [n (subs title start end)])))

(defn- overlaps?
  "True when one phrase contains the other, so a refused \"Open Thread\" does
   not come back as \"Thread\"."
  [a b]
  (boolean (or (re-find (phrase-pattern a) b) (re-find (phrase-pattern b) a))))

(defn- refused?
  "Already a rule, or dismissed."
  [known {:keys [field value]}]
  (some (fn [k]
          (and (= field (:field k))
               (case field
                 "title" (overlaps? value (:value k))
                 "words" (= "at-most" (:op k))
                 (same-text? value (:value k)))))
        known))

(defn- evidence
  "Counts for a candidate rule, or nil when the feed's history argues against it."
  [posts candidate]
  (let [matching (filter #(rule-reason candidate %) posts)
        disliked (count (filter #(= -1 (:rating %)) matching))]
    (when (and (>= disliked 3)
               (not-any? #(= 1 (:rating %)) matching)
               (<= (count matching) (* 0.6 (count posts))))
      disliked)))

(defn- title-candidate [posts current known]
  (->> (title-phrases (:title current))
       (keep (fn [[n text]]
               (let [c {:field "title" :op "contains" :value text}]
                 (when-not (refused? known c)
                   (when-let [hits (evidence posts c)]
                     (assoc c :rank [n hits (count text)] :hits hits))))))
       (sort-by :rank)
       last))

(defn- tag-candidate [posts current known]
  (->> (:tags current)
       (keep (fn [tag]
               (let [c {:field "tags" :op "contains" :value tag}]
                 (when-not (refused? known c)
                   (when-let [hits (evidence posts c)]
                     (assoc c :hits hits))))))
       (sort-by :hits)
       last))

(defn- length-candidate [posts current known]
  (let [disliked (filter #(= -1 (:rating %)) posts)
        liked (filter #(= 1 (:rating %)) posts)]
    (when (and (>= (count disliked) 3) (>= (count liked) 2) (= -1 (:rating current)))
      (let [shortest (apply min (map :word-count disliked))
            longest-liked (apply max (map :word-count liked))
            value (* 100 (quot shortest 100))
            c {:field "words" :op "at-most" :value (str value)}]
        (when (and (> shortest 1000)
                   (> shortest longest-liked)
                   (>= value longest-liked)
                   (not (refused? known c)))
          (assoc c :hits (count disliked)))))))

(defn- author-candidate [posts {:keys [author]} known]
  (when (and (not (str/blank? author))
             (not-every? #(same-text? author (:author %)) posts))
    (let [c {:field "author" :op "contains" :value author}
          matching (filter #(rule-reason c %) posts)
          disliked (count (filter #(= -1 (:rating %)) matching))]
      (when (and (>= disliked 3)
                 (not-any? #(= 1 (:rating %)) matching)
                 (< (count matching) (count posts))
                 (not (refused? known c)))
        (assoc c :hits disliked)))))

(defn- suggestion-text [feed-title {:keys [field value hits]}]
  (str "You've ☹-ed " hits " posts from " feed-title " "
       (case field
         "title" (str "with “" value "” in the title")
         "tags" (str "tagged " value)
         "words" (str "longer than " value " words")
         "author" (str "by " value))
       ". Filter those?"))

(defn suggest-rule
  "A filter worth offering after `current` was ☹-ed, or nil. `posts` is the
   feed's history including `current`; `known` holds existing rules and
   dismissed suggestions as {:field :value}."
  [feed posts current known]
  (when (= -1 (:rating current))
    (when-let [c (or (title-candidate posts current known)
                     (tag-candidate posts current known)
                     (length-candidate posts current known)
                     (author-candidate posts current known))]
      {:feed-id (:id feed)
       :field (:field c)
       :op (:op c)
       :value (:value c)
       :text (suggestion-text (:title feed) c)})))
