(ns roar.app-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc]
            [roar.app :as app]
            [roar.curate :as curate]
            [roar.db :as db]
            [roar.fetch :as fetch]
            [roar.model :as model]
            [roar.temp-db :refer [*db* call-with-db]]
            [roar.time :as time]))

(use-fixtures :each call-with-db)

(def day 86400000)
(def now (System/currentTimeMillis))

(defn- post [guid title age-days & {:as more}]
  (merge {:guid guid :title title :url (str "https://a.example.com/" guid)
          :published-at (some->> age-days (* day) long (- now))
          :content-html (str "<p>" (str/join " " (repeat 400 "word")) "</p>")
          :tags []}
         more))

(defn- parsed [title posts]
  {:title title :site-url "https://a.example.com/" :posts posts})

(defn- add! [url title & posts]
  (app/store-feed! *db* now url (parsed title posts) {}))

(defn- titles [posts] (map :title posts))
(defn- menu-titles [] (map (comp :title :feed) (app/menu *db* now)))
(defn- only-post [feed title]
  (first (filter #(= title (:title %))
                 (let [page (app/feed-page *db* now (:id feed))]
                   (concat (:visible page) (:filtered page))))))

(deftest menu-groups-and-orders
  (let [a (add! "https://a.example.com/feed" "A" (post "1" "a1" 5) (post "2" "a2" 6)
                (post "3" "a3" 7) (post "4" "a4" 8))
        b (add! "https://b.example.com/feed" "B" (post "1" "b1" 1))]
    (add! "https://c.example.com/feed" "C")
    (is (= ["B" "A"] (menu-titles)) "newest first; a blog with nothing is absent")
    (is (= ["a1" "a2" "a3"] (titles (:posts (second (app/menu *db* now))))))
    (testing "filtered posts neither show nor move the blog up"
      (app/add-rule! *db* {:feed-id (:id b) :field "title" :op "contains" :value "b1"})
      (is (= ["A"] (menu-titles))))
    (testing "opened posts stay, greyed"
      (app/open-post! *db* now (:id (only-post a "a1")))
      (is (= now (:opened-at (first (:posts (first (app/menu *db* now))))))))
    (testing "N is a setting"
      (app/set-setting! *db* :posts-per-feed "1")
      (is (= ["a1"] (titles (:posts (first (app/menu *db* now)))))))))

(deftest storing-again-keeps-what-the-reader-did
  (let [a (add! "https://a.example.com/feed" "A" (post "g" "Old title" 3) (post "u" "Undated" nil))
        id (:id (only-post a "Old title"))]
    (app/progress! *db* now id {:fraction 0.8 :position "3:10"})
    (app/progress! *db* now id {:fraction 0.2 :position "1:0"})
    (app/rate! *db* now id 1)
    (let [undated (:published-at (only-post a "Undated"))]
      (app/store-feed! *db* (+ now day) "http://www.a.example.com/feed/"
                       (parsed "A" [(post "g" "New title" 1) (post "u" "Undated" nil)
                                    (post "f" "Future" -30)])
                       {})
      (let [p (app/post *db* now id)]
        (is (= ["New title" 0.8 "1:0" 1 (- now (* 3 day))]
               ((juxt :title :read-fraction :position :rating :published-at) p)))
        (is (str/starts-with? (:content-html p) "<p>")))
      (is (= undated (:published-at (only-post a "Undated"))))
      (is (= (+ now day) (:published-at (only-post a "Future"))) "clamped")
      (is (= 1 (count (mapcat :feeds (app/levels *db*))))))))

(deftest feed-html-is-sanitised-when-stored
  (let [a (add! "https://a.example.com/feed" "A"
                (post "1" "x" 1 :content-html "<p onclick=y>hi<script>bad()</script></p>"))]
    (is (= "<p>hi</p>" (:content-html (app/post *db* now (:id (only-post a "x"))))))
    (is (nil? (app/post *db* now 999)))))

(deftest rules-and-feed-page
  (let [a (add! "https://a.example.com/feed" "A"
                (post "1" "Sponsored thing" 1 :tags ["ads" "misc"])
                (post "2" "Real thing" 2 :tags ["misc"]))
        rule (app/add-rule! *db* {:feed-id nil :field "title" :op "contains" :value " sponsored "})
        page (app/feed-page *db* now (:id a))]
    (is (= ["Real thing"] (titles (:visible page))))
    (is (= {:kind :rule :text "“sponsored” ∈ title" :rule-id (:id rule)}
           (:hidden-reason (first (:filtered page)))))
    (is (= [rule] (:rules page)))
    (is (= ["misc" "ads"] (:tags page)))
    (is (= rule (app/add-rule! *db* {:field "title" :op "contains" :value "sponsored"})) "no duplicates")
    (app/update-rule! *db* (:id rule) {:op "contains" :value "real"})
    (is (= ["Sponsored thing"] (titles (:visible (app/feed-page *db* now (:id a))))))
    (app/delete-rule! *db* (:id rule))
    (is (= 2 (count (:visible (app/feed-page *db* now (:id a))))))
    (doseq [bad [{:field "size" :op "contains" :value "x"}
                 {:field "title" :op "at-least" :value "x"}
                 {:field "title" :op "contains" :value "  "}
                 {:field "words" :op "at-least" :value "lots"}
                 {:field {} :op "contains" :value "x"}
                 {:field "title" :op 5 :value "x"}
                 {:field "title" :op "contains" :value ["x"]}
                 {:feed-id {} :field "title" :op "contains" :value "x"}
                 {:feed-id 999 :field "title" :op "contains" :value "x"}]]
      (is (= :invalid (try (app/add-rule! *db* bad) nil
                           (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
          (pr-str bad)))
    (is (nil? (app/feed-page *db* now 999)))))

(deftest a-rule-cannot-be-edited-into-another
  (let [one (app/add-rule! *db* {:field "title" :op "contains" :value "one"})
        two (app/add-rule! *db* {:field "title" :op "contains" :value "two"})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already a filter"
                          (app/update-rule! *db* (:id two) {:value "one"})))
    (is (= two (app/update-rule! *db* (:id two) {:value "two"})) "saving it unchanged is fine")
    (is (= [one two] (with-open [conn (next.jdbc/get-connection *db*)] (#'app/all-rules conn))))))

(deftest only-a-real-suggestion-can-be-dismissed
  (doseq [bad [{:feed-id 999 :field "title" :op "contains" :value "x"}
               {:field "title" :op "contains" :value "x"}
               {:feed-id 1 :field "size" :op "contains" :value "x"}]]
    (is (= :invalid (try (app/dismiss-suggestion! *db* bad) nil
                         (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
        (pr-str bad))))

(deftest suggestions
  (let [a (add! "https://a.example.com/feed" "alice's blog"
                (post "1" "Open Thread 1" 1) (post "2" "Open Thread 2" 2) (post "3" "Open Thread 3" 3)
                (post "4" "Ants" 4) (post "5" "Bees" 5))
        rate #(app/rate! *db* now (:id (only-post a %)) -1)]
    (is (nil? (rate "Open Thread 1")))
    (is (nil? (rate "Open Thread 2")))
    (let [s (rate "Open Thread 3")]
      (is (= {:feed-id (:id a) :field "title" :op "contains" :value "Open Thread"}
             (dissoc s :text)))
      (app/dismiss-suggestion! *db* s)
      (is (nil? (rate "Open Thread 3")) "dismissed for good"))
    (is (nil? (app/rate! *db* now (:id (only-post a "Ants")) 1)))))

(deftest levels-and-hand-back
  (let [a (add! "https://a.example.com/feed" "A" (post "1" "x" 1))
        level #(first (for [l (app/levels *db*) f (:feeds l)] [(:level l) (:level-source f)]))]
    (is (= curate/levels (map :level (app/levels *db*))))
    (is (= ["always" "auto"] (level)))
    (app/set-level! *db* now (:id a) "sometimes")
    (is (= ["sometimes" "user"] (level)))
    (is (empty? (app/menu *db* now)))
    (is (= :level (:kind (:hidden-reason (only-post a "x")))))
    (app/set-level! *db* now (:id a) "auto")
    (is (= ["bangers" "auto"] (level)) "automatic never means sometimes foods")
    (is (thrown? clojure.lang.ExceptionInfo (app/set-level! *db* now (:id a) "never")))))

(deftest shelves-and-marks
  (add! "https://z.example.com/feed" "zed" (post "1" "old" 40))
  (add! "https://a.example.com/feed" "Amy" (post "1" "fresh" 2))
  (let [b (add! "https://b.example.com/feed" "bob" (post "1" "Liked one" 20) (post "2" "Liked two" 3))]
    (app/rate! *db* now (:id (only-post b "Liked one")) 1)
    (app/add-rule! *db* {:feed-id (:id b) :field "title" :op "contains" :value "nothing"})
    (let [shelves (app/shelves *db* now)
          feeds (:feeds (second shelves))]
      (is (= curate/buckets (map :bucket shelves)))
      (is (= ["Amy" "bob" "zed"] (map :title feeds)))
      (is (= [:new :pick nil] (map :mark feeds)))
      (is (= ["Liked two" "Liked one"] (titles (:posts (second feeds))))))))

(deftest picks-are-few-and-varied
  (doseq [n (range 7)]
    (add! (str "https://f" n ".example.com/feed") (str "F" n)
          (post "1" (str "newer " n) (+ 1 n)) (post "2" (str "older " n) 20) (post "3" "ancient" 31)))
  (let [picks (app/picks *db* now)]
    (is (= (for [n (range 5)] (str "newer " n)) (titles picks)) "one per blog, newest among equals")
    (app/open-post! *db* now (:id (first picks)))
    (is (= (for [n (range 1 6)] (str "newer " n)) (titles (app/picks *db* now)))
        "an opened post makes way for another blog")))

(deftest batch-waits-for-sunday
  (let [boundary (curate/batch-boundary now)
        a (add! "https://a.example.com/feed" "A"
                (post "1" "before" nil :published-at (dec boundary))
                (post "2" "after" nil :published-at boundary))]
    (app/set-level! *db* now (:id a) "batch")
    (is (= ["before"] (titles (:posts (first (app/menu *db* now))))))
    (is (= "waiting for Sunday's batch" (:text (:hidden-reason (only-post a "after")))))))

(deftest bangers-need-the-threshold
  (let [a (add! "https://a.example.com/feed" "A" (post "1" "x" 1))]
    (app/set-level! *db* now (:id a) "bangers")
    (is (= ["A"] (menu-titles)) "a neutral 3.5 is visible")
    (app/set-setting! *db* :threshold 3.6)
    (is (empty? (app/menu *db* now)))
    (is (= "predicted score = 3.50 < 3.6" (:text (:hidden-reason (only-post a "x")))))))

(deftest subscribing
  (let [calls (atom 0)
        doc (parsed "A" [(post "1" "x" 1)])]
    (with-redefs [fetch/find-feed (fn [_] (swap! calls inc)
                                    {:url "https://a.example.com/feed.xml" :parsed doc :etag "e"})]
      (let [{:keys [feed new?]} (app/subscribe! *db* now "a.example.com")
            id (:id (only-post feed "x"))]
        (is new?)
        (app/rate! *db* now id 1)
        (is (= {:feed feed :new? false} (app/subscribe! *db* now "https://www.a.example.com/")))
        (is (= 1 @calls) "a known address needs no network")
        (is (false? (:new? (app/subscribe! *db* now "https://other.example.com/"))) "same feed by redirect")
        (app/unsubscribe! *db* (:id feed))
        (is (empty? (app/menu *db* now)))
        (is (nil? (app/feed-page *db* now (:id feed))))
        (is (empty? (:posts (app/search *db* now "x"))))
        (is (:new? (app/subscribe! *db* now "a.example.com/feed.xml")))
        (is (= 1 (:rating (app/post *db* now id))) "old state is back")
        (app/unsubscribe! *db* (:id feed))
        (app/resubscribe! *db* (:id feed))
        (is (= ["A"] (menu-titles)))
        (is (= 1 (count (mapcat :feeds (app/levels *db*)))))))
    (is (thrown? clojure.lang.ExceptionInfo (app/subscribe! *db* now "  ")))))

(deftest searching
  (add! "https://zebra.example.com/feed" "The Zebra Crossing"
        (post "1" "Quantum leaps" 1 :content-html "<p>about marmalade</p>"))
  (add! "https://a.example.com/feed" "Crossword corner")
  (add! "https://b.example.com/feed" "Uncross")
  (let [find #(app/search *db* now %)]
    (is (= ["Crossword corner" "The Zebra Crossing" "Uncross"] (map :title (:feeds (find "cross")))))
    (is (= ["Quantum leaps"] (titles (:posts (find "marmal")))))
    (is (= ["Quantum leaps"] (titles (:posts (find "quan lea")))))
    (doseq [q ["" "  " "\"" "*" "-" "a\"b OR (" "NEAR(" "title:x" "'"]]
      (is (map? (find q)) q))
    (is (= {:feeds [] :posts [] :directory []} (find "")))
    (app/rename-feed! *db* 1 "Stripes")
    (is (= ["Stripes"] (map :title (:feeds (find "stri")))))
    (app/rename-feed! *db* 1 " ")
    (is (= ["The Zebra Crossing"] (map :title (:feeds (find "zebra")))))))

(deftest settings-and-token
  (is (= {:slider 0.6 :posts-per-feed 3 :threshold 3.5} (app/settings *db*)))
  (app/set-setting! *db* "slider" "7")
  (app/set-setting! *db* :posts-per-feed 0)
  (app/set-setting! *db* :threshold 4)
  (is (= {:slider 1.0 :posts-per-feed 1 :threshold 4.0} (app/settings *db*)))
  (doseq [[k v] [[:colour 1] [:slider "NaN"] [:slider ""]]]
    (is (thrown? clojure.lang.ExceptionInfo (app/set-setting! *db* k v))))
  (is (= (app/share-token *db*) (app/share-token *db*)))
  (is (< 20 (count (app/share-token *db*)))))

(deftest opml-round-trip
  (let [opml "<opml><body><outline text='Folder'><outline text='One &amp; only' xmlUrl='https://one.example.com/f?a=1&amp;b=2'/>
              <outline xmlUrl='https://two.example.com/f'/></outline><outline xmlUrl='ftp://no'/></body></opml>"]
    (is (= {:added 2 :failed 1} (app/import-opml! *db* now opml)))
    (is (= {:added 0 :failed 0} (app/import-opml! *db* now (app/export-opml *db*))))
    (is (= ["One & only" "two.example.com"] (map :title (:feeds (first (app/levels *db*))))))))

(deftest tidying
  (let [a (add! "https://a.example.com/feed" "A" (post "1" "x" 1))
        b (add! "https://b.example.com/feed" "B")
        state #(into {} (for [s (app/shelves *db* now) f (:feeds s)] [(:title f) [(:bucket s) (:level f)]]))]
    (doseq [n (range 6)]
      (app/store-feed! *db* now "https://a.example.com/feed"
                       (parsed "A" [(post (str "n" n) (str "t" n) 2)]) {}))
    (db/exec! *db* ["UPDATE feeds SET added_at = ?, level_changed_at = ?, bucket_changed_at = ?"
                    (- now (* 30 day)) (- now (* 30 day)) (- now (* 30 day))])
    (app/tidy! *db* now)
    (is (= {"A" ["deep cuts" "always"] "B" ["deep cuts" "always"]} (state))
        "with nothing read at all, levels stay")
    (testing "once something is being read, an ignored blog steps down, once"
      (app/progress! *db* now (:id (only-post a "x")) {:fraction 1})
      (app/tidy! *db* now)
      (app/tidy! *db* now)
      (is (= "batch" (second (get (state) "A")))))
    (is (some? b))))

(deftest a-busy-filtered-blog-stays-on-the-menu
  (let [a (apply add! "https://a.example.com/feed" "A"
                 (post "essay" "Essay" 4)
                 (for [n (range 320)] (post (str n) (str "Links " n) 1)))]
    (app/add-rule! *db* {:feed-id (:id a) :field "title" :op "contains" :value "links"})
    (is (= ["Essay"] (titles (:posts (first (app/menu *db* now))))))))

(deftest undated-archives-do-not-pose-as-new
  (let [undated (fn [guid & {:as more}] (apply post guid guid nil (apply concat more)))
        updated (- now (* 100 day))
        store! (fn [at posts]
                 (app/store-feed! *db* at "https://u.example.com/feed"
                                  (assoc (parsed "U" posts) :updated-at updated) {}))
        feed (store! now [(undated "top") (undated "next")
                          (undated "dated" :url "https://u.example.com/2020/03/04/x")])
        date #(:published-at (only-post feed %))]
    (is (= (- updated (* 7 day)) (date "top")))
    (is (= (- updated (* 14 day)) (date "next")))
    (is (= (time/parse-date "2020-03-04") (date "dated")))
    (store! (+ now day) [(undated "arrived")])
    (is (= (+ now day) (date "arrived")) "on a later refresh, undated means new")))

(deftest reading-does-not-make-the-next-page-wait-for-training
  (let [a (add! "https://a.example.com/feed" "A" (post "1" "x" 1))
        id (:id (only-post a "x"))
        gate (promise)
        train model/train]
    (app/menu *db* now)
    (with-redefs [model/train (fn [examples] @gate (train examples))]
      (app/open-post! *db* now id)
      (let [quick #(deref (future (%)) 2000 :waited)]
        (is (not= :waited (quick #(app/menu *db* now))))
        (is (not= :waited (quick #(app/post *db* now id)))))
      (deliver gate true))))
