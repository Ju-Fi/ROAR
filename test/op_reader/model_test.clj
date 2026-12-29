(ns op-reader.model-test
  (:require [clojure.test :refer [deftest is testing]]
            [op-reader.model :as model]))

(def day 86400000)
(def now (* 1000 day))
(def the-feed {:id 1 :added-at 0})

(defn- post [title & {:as more}]
  (merge {:title title :tags [] :word-count 500 :published-at (- now (* 30 day))
          :rating 0 :opened-at nil :read-fraction 0.0}
         more))

(defn- fit [slider posts]
  (model/train (mapcat #(model/examples-for % the-feed slider now) posts)))

(deftest neutral-is-exactly-the-threshold
  (is (= 3.5 (model/score (model/train []) (post "Anything") the-feed)))
  (is (= 3.5 (model/score (fit 0.6 []) (post "Anything" :tags ["x"] :author "a") {:id 9}))))

(deftest learns-from-ratings
  (let [m (fit 0.0 [(post "Rust tricks" :rating 1) (post "Rust again" :rating 1)
                    (post "Gossip weekly" :rating -1) (post "Gossip monthly" :rating -1)])
        s #(model/score m (post %) the-feed)]
    (is (< (s "Gossip daily") 3.5 (s "Rust daily")))
    (is (every? #(<= 1.0 % 5.0) (map s ["Gossip weekly" "Rust tricks"])))))

(deftest implicit-evidence
  (let [weights (fn [p slider] (map (juxt :y :weight) (model/examples-for p the-feed slider now)))
        opened (- now (* 2 day))]
    (is (= [[1.0 0.6]] (weights (post "a" :opened-at opened :read-fraction 0.5) 0.6)))
    (is (= [[0.0 0.3]] (weights (post "a" :opened-at opened :read-fraction 0.1) 0.6)))
    (is (= [] (weights (post "a" :opened-at (- now 1000) :read-fraction 0.1) 0.6)) "give it a day")
    (is (= [] (weights (post "a" :opened-at opened :read-fraction 0.3) 0.6)))
    (is (= [[0.0 0.12]] (map (fn [[y w]] [y (/ (Math/round (* 100.0 w)) 100.0)]) (weights (post "a") 0.6))))
    (is (= [] (weights (post "a" :published-at (- now (* 13 day))) 0.6)))
    (is (= [] (weights (post "a" :published-at (- now (* 91 day))) 0.6)))
    (is (= [] (model/examples-for (post "a") {:id 1 :added-at now} 0.6 now)) "from before subscribing")
    (testing "the slider shifts weight, and a rated post counts both ways"
      (let [both (post "a" :rating -1 :opened-at opened :read-fraction 1.0)]
        (is (= [[0.0 0.8] [1.0 0.6]] (weights both 0.6)))
        (is (= [[0.0 2.0]] (weights both 0.0)))
        (is (= [[1.0 1.0]] (weights both 1.0)))))))

(deftest slider-decides-between-saying-and-doing
  (let [posts (for [n (range 4)] (post (str "Cats " n) :rating -1 :opened-at 0 :read-fraction 1.0))
        s #(model/score (fit % posts) (post "Cats 9") the-feed)]
    (is (< (s 0.0) 3.5 (s 1.0)))))
