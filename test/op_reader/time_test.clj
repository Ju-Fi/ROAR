(ns op-reader.time-test
  (:require [clojure.test :refer [deftest is testing]]
            [op-reader.time :as time]))

(deftest ages
  (let [now 100000000000
        at #(time/ago now (- now %))]
    (is (= ["now" "now" "5m" "3h" "4d" "3w" "7mo" "11mo" "2y"]
           (map at [-5000 59000 (* 5 time/minute) (* 3 time/hour) (* 4 time/day)
                    (* 22 time/day) (* 215 time/day) (* 364 time/day) (* 800 time/day)])))))

(deftest full-dates
  (is (= "10 June 2003, 04:00" (time/full 1055217600000 java.time.ZoneOffset/UTC))))

(deftest feed-dates
  (testing "the same instant in the spellings feeds use"
    (doseq [s ["Tue, 10 Jun 2003 04:00:00 GMT" "10 Jun 2003 04:00 +0000" "Tue, 10 Jun 03 00:00:00 EDT"
               "Tuesday, 10 June 2003 06:00:00 +02:00" "Mon, 09 Jun 2003 21:00:00 PDT"
               "2003-06-10T04:00:00Z" "2003-06-10T06:00:00+02:00" "2003-06-10 04:00:00.123"
               "2003-06-10T04:00:00+0000" "Tue, 10 Jun 2003 04:00:00 +0000 (UTC)"]]
      (is (= 1055217600000 (time/parse-date s)) s)))
  (testing "less tidy spellings"
    (doseq [s ["Jun 10, 2003 04:00 GMT" "June 10, 2003 4:00 AM" "Tue Jun 10 04:00:00 2003"
               "Tue Jun 10 04:00:00 UTC 2003" "2003/06/10 04:00:00" "2003-06-10T00:00:00 EDT"
               "Tue, 10 Jun 2003 04:00:00 AM GMT" "Mon, 09 Jun 2003 09:00:00 PM PDT"
               "2003-06-09T24:00:00-04:00"]]
      (is (= 1055217600000 (time/parse-date s)) s))
    (is (= (time/parse-date "2003-06-10") (time/parse-date "June 10th, 2003")
           (time/parse-date "2003/6/10") (time/parse-date "Jun 10, 2003 12:00 AM"))))
  (is (= 1055203200000 (time/parse-date "2003-06-10")))
  (doseq [s [nil "" "yesterday" "2003-13-40" "Tue, 10 Foo 2003 04:00:00 GMT"]]
    (is (nil? (time/parse-date s)) (str s))))
