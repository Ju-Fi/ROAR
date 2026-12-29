(ns op-reader.demo-test
  "The demo has to show every feature, so check that it does."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [op-reader.app :as app]
            [op-reader.demo :as demo]
            [op-reader.html :as html]
            [op-reader.temp-db :refer [*db* call-with-db]]))

(use-fixtures :once call-with-db)

(deftest shows-everything
  (let [now (System/currentTimeMillis)
        _ (demo/seed! *db* now)
        shelves (app/shelves *db* now)
        feeds (mapcat :feeds shelves)
        pages (map #(app/feed-page *db* now (:id %)) feeds)
        reasons (map :hidden-reason (mapcat :filtered pages))
        all (mapcat #(concat (:visible %) (:filtered %)) pages)
        named (fn [title] (first (filter #(= title (:title %)) all)))]
    (is (= 14 (count feeds)))
    (is (every? #(seq (:feeds %)) shelves))
    (is (every? #(seq (:feeds %)) (app/levels *db*)))
    (is (= #{:rule :score :batch :level} (set (map :kind reasons))))
    (is (= 5 (count (set (keep :rule-id reasons)))) "every rule hides something")
    (is (= #{:new :pick nil} (set (map :mark feeds))))
    (is (= 5 (count (app/picks *db* now))))
    (let [reader (:content-html (app/post *db* now (:id (named "Annotating a book I disagree with"))))
          rendered (html/render reader nil)]
      (doseq [part ["class=\"fn-ref\"" "table-wrap" "$$" "\\(p\\)" "<math" "<details"]]
        (is (str/includes? rendered part) part)))
    (let [suggestion (app/rate! *db* now (:id (named "Open Thread 214")) -1)]
      (is (= "Open Thread" (:value suggestion))))
    (app/tidy! *db* now)
    (is (= (map (comp count :feeds) shelves) (map (comp count :feeds) (app/shelves *db* now)))
        "startup tidying does not undo the arrangement")))
