(ns op-reader.curate-test
  (:require [clojure.test :refer [deftest is testing]]
            [op-reader.curate :as curate])
  (:import (java.time ZoneId ZonedDateTime)))

(def day 86400000)

(def a-post {:title "Open Thread 12: Economics" :tags ["Economics" "meta"] :author "Bob Smith"
             :word-count 312 :published-at 1000 :score 3.5})

(defn- reason [field op value post]
  (curate/rule-reason {:field field :op op :value value} post))

(deftest every-row-of-the-rules-table
  (is (= "“open thread” ∈ title" (reason "title" "contains" "open thread" a-post)))
  (is (nil? (reason "title" "contains" "pen Thread" a-post)) "whole words only")
  (is (nil? (reason "title" "contains" "Economic" a-post)))
  (is (= "“C++” ∈ title" (reason "title" "contains" "C++" {:title "Why C++?"})))
  (is (= "economics ∈ tags" (reason "tags" "contains" "economics" a-post)))
  (is (nil? (reason "tags" "contains" "econ" a-post)) "a tag must equal it")
  (is (= "“bob” ∈ author" (reason "author" "contains" "bob" a-post)))
  (is (nil? (reason "author" "contains" "bob" (dissoc a-post :author))))
  (is (= "number of words = 312 < 1000" (reason "words" "at-least" "1000" a-post)))
  (is (nil? (reason "words" "at-least" "312" a-post)))
  (is (= "number of words = 4927 > 3000" (reason "words" "at-most" "3000" (assoc a-post :word-count 4927))))
  (is (nil? (reason "words" "at-most" "312" a-post))))

(deftest hidden-reasons
  (let [ctx {:level "always" :rules [] :threshold 3.5 :boundary 2000}
        why (fn [ctx-changes post-changes]
              (curate/hidden-reason (merge ctx ctx-changes) (merge a-post post-changes)))]
    (is (nil? (why {} {})))
    (is (= {:kind :rule :text "meta ∈ tags" :rule-id 7}
           (why {:level "sometimes" :rules [{:id 7 :field "tags" :op "contains" :value "meta"}]} {}))
        "rules come first")
    (is (= {:kind :level :text "sometimes foods" :rule-id nil} (why {:level "sometimes"} {:opened-at 1})))
    (testing "batch"
      (is (nil? (why {:level "batch"} {:published-at 1999})))
      (is (= :batch (:kind (why {:level "batch"} {:published-at 2000}))) "not before the boundary")
      (is (= "waiting for Sunday's batch" (:text (why {:level "batch"} {:published-at 3000}))))
      (is (nil? (why {:level "batch"} {:published-at 3000 :opened-at 1}))))
    (testing "bangers"
      (is (nil? (why {:level "bangers"} {:score 3.5})) "neutral is visible")
      (is (= "predicted score = 2.71 < 3.5" (:text (why {:level "bangers"} {:score 2.71}))))
      (is (= "predicted score = 3.90 < 4" (:text (why {:level "bangers" :threshold 4.0} {:score 3.9}))))
      (is (nil? (why {:level "bangers"} {:score 1.0 :opened-at 1}))))))

(deftest batch-boundaries
  (let [zone (ZoneId/of "Europe/Paris")
        at (fn [y m d h mi] (-> (ZonedDateTime/of y m d h mi 0 0 zone) .toInstant .toEpochMilli))]
    ;; 27 December 2026 is a Sunday
    (is (= (at 2026 12 27 0 0) (curate/batch-boundary (at 2026 12 27 0 0) zone)))
    (is (= (at 2026 12 27 0 0) (curate/batch-boundary (at 2027 1 2 23 59) zone)))
    (is (= (at 2026 12 20 0 0) (curate/batch-boundary (at 2026 12 26 23 59) zone)))
    (testing "across a clock change"
      (is (= (at 2026 3 29 0 0) (curate/batch-boundary (at 2026 3 29 12 0) zone))))))

(deftest buckets-by-real-reading
  (let [stats #(merge {:published-90 0 :read-90 0 :read-180 0 :read-ever 0} %)]
    (is (= "special friends" (curate/reading-bucket (stats {:published-90 6 :read-90 4}))))
    (is (= "occasional reads" (curate/reading-bucket (stats {:published-90 10 :read-90 2}))))
    (is (= "deep cuts" (curate/reading-bucket (stats {:published-90 50 :read-90 1 :read-180 1}))))
    (is (= "deep cuts" (curate/reading-bucket (stats {}))))
    (is (= "fond memories" (curate/reading-bucket (stats {:read-ever 4}))))))

(deftest buckets-move-slowly
  (let [now (* 100 day)
        feed {:bucket "special friends" :added-at 0 :bucket-changed-at 0}
        unread {:published-90 9 :read-90 0 :read-180 0 :read-ever 9}]
    (is (= "occasional reads" (curate/next-bucket feed unread now)) "one step only")
    (is (= "special friends" (curate/next-bucket (assoc feed :bucket-changed-at (- now (* 13 day))) unread now)))
    (is (= "occasional reads" (curate/next-bucket (assoc feed :bucket-changed-at (- now (* 14 day))) unread now)))
    (is (= "special friends" (curate/next-bucket (assoc feed :added-at (- now (* 13 day))) unread now)))))

(deftest auto-levels-move-slowly
  (let [now (* 100 day)
        feed {:level "always" :level-source "auto" :added-at 0 :level-changed-at 0}
        ignored {:published-60 20 :read-60 0}
        move (fn [changes stats] (curate/auto-level (merge feed changes) stats now))]
    (is (= "batch" (move {} ignored)) "one step")
    (is (= "bangers" (move {:level "batch"} ignored)))
    (is (= "bangers" (move {:level "bangers"} ignored)) "never to sometimes")
    (is (= "batch" (move {:level "bangers"} {:published-60 10 :read-60 9})))
    (is (= "always" (move {} {:published-60 10 :read-60 9})))
    (is (= "always" (move {:level-source "user"} ignored)))
    (is (= "sometimes" (move {:level "sometimes"} ignored)))
    (is (= "always" (move {} {:published-60 4 :read-60 0})) "too little to judge")
    (is (= "always" (move {:level-changed-at (- now (* 13 day))} ignored)))
    (is (= "batch" (move {:level-changed-at (- now (* 14 day))} ignored)) "once per 14 days")
    (is (= "always" (move {:added-at (- now (* 13 day))} ignored)) "never a new feed")))

;; --- suggestions

(def the-blog {:id 1 :title "alice's blog"})

(defn- p
  ([title rating] (p title rating {}))
  ([title rating more] (merge {:title title :rating rating :tags [] :author "Alice" :word-count 500} more)))

(def filler (mapv #(p (str "Other subject " %) 0) (range 10)))

(defn- suggest
  ([posts] (suggest posts []))
  ([posts known] (curate/suggest-rule the-blog (into posts filler) (first posts) known)))

(deftest title-suggestions
  (let [posts (vec (for [n (range 7)] (p (str "Open Thread " (+ 100 n)) -1)))]
    (is (= {:feed-id 1 :field "title" :op "contains" :value "Open Thread"
            :text "You've ☹-ed 7 posts from alice's blog with “Open Thread” in the title. Filter those?"}
           (suggest posts)))
    (testing "guardrails"
      (is (nil? (suggest (vec (take 2 posts)))) "three are needed")
      (is (some? (suggest (vec (take 3 posts)))))
      (is (nil? (suggest (conj posts (p "Open Thread 1" 1)))) "a liked post vetoes")
      (is (nil? (curate/suggest-rule the-blog posts (first posts) [])) "over 60% of all posts")
      (is (nil? (suggest posts [{:field "title" :value "open thread"}])) "dismissed or existing")
      (is (nil? (suggest posts [{:field "title" :value "Open Thread 100"}])))
      (is (nil? (suggest (assoc posts 0 (p "Open Thread 100" 0)))) "only after a ☹"))))

(deftest phrases-avoid-stopwords
  (is (nil? (suggest (vec (for [n ["x" "y" "z"]] (p (str "The " n) -1))))))
  (is (= "Links" (:value (suggest (vec (for [n ["x" "y" "z"]] (p (str "Links of " n) -1)))))))
  (is (= "State of Play" (:value (suggest (vec (for [n ["x" "y" "z"]] (p (str "State of Play " n) -1))))))
      "stopwords may sit inside a phrase"))

(deftest tag-length-and-author-suggestions
  (testing "title beats tag"
    (is (= "title" (:field (suggest (vec (for [n (range 3)] (p (str "Gossip " n) -1 {:tags ["gossip"]})))))))) 
  (let [tagged (vec (for [w ["ant" "bee" "cat"]] (p w -1 {:tags ["sport"]})))]
    (is (= ["tags" "sport"] ((juxt :field :value) (suggest tagged))))
    (is (nil? (suggest tagged [{:field "tags" :value "Sport"}])))
    (is (nil? (curate/suggest-rule the-blog tagged (first tagged) [])) "tag on every post"))
  (let [long-ones (mapv (fn [w n] (p w -1 {:word-count n})) ["ant" "bee" "cat"] [3456 5000 4000])
        liked (mapv (fn [w] (p w 1 {:word-count 900})) ["dog" "eel"])
        posts (into long-ones liked)
        s (suggest posts)]
    (is (= ["words" "at-most" "3400"] ((juxt :field :op :value) s)))
    (is (= "You've ☹-ed 3 posts from alice's blog longer than 3400 words. Filter those?" (:text s)))
    (is (nil? (suggest (vec (butlast posts)))) "two liked posts are needed")
    (is (nil? (suggest (conj posts (p "fox" 1 {:word-count 3500})))) "a liked post is as long")
    (is (nil? (suggest (assoc posts 0 (p "ant" -1 {:word-count 1000}))))))
  (let [by-bob (vec (for [w ["ant" "bee" "cat"]] (p w -1 {:author "Bob"})))]
    (is (= ["author" "Bob"] ((juxt :field :value) (suggest by-bob))))
    (is (nil? (curate/suggest-rule the-blog by-bob (first by-bob) [])) "wrote everything")))
