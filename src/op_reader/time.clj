(ns op-reader.time
  "Ages and feed dates. All instants are epoch milliseconds."
  (:require [clojure.string :as str])
  (:import (java.time Instant LocalDateTime ZoneId ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.util Locale)))

(def minute 60000)
(def hour (* 60 minute))
(def day (* 24 hour))

(defn ago
  "A compact age such as \"3h\"; future instants read as \"now\" because feed
   clocks are often wrong."
  [now ms]
  (let [d (max 0 (- now ms))
        days (quot d day)]
    (cond
      (< d minute) "now"
      (< d hour) (str (quot d minute) "m")
      (< d day) (str (quot d hour) "h")
      (< days 7) (str days "d")
      (< days 30) (str (quot days 7) "w")
      (< days 365) (str (min 11 (quot days 30)) "mo")
      :else (str (quot days 365) "y"))))

(def ^:private full-format
  (DateTimeFormatter/ofPattern "d MMMM yyyy, HH:mm" Locale/ENGLISH))

(defn full
  "The date and time in words, such as \"3 May 2026, 14:05\", local by default."
  ([ms] (full ms (ZoneId/systemDefault)))
  ([ms ^ZoneId zone]
   (.format ^DateTimeFormatter full-format (.atZone (Instant/ofEpochMilli ms) zone))))

(def ^:private months
  (zipmap ["jan" "feb" "mar" "apr" "may" "jun" "jul" "aug" "sep" "oct" "nov" "dec"] (range 1 13)))

(def ^:private zone-hours
  {"ut" 0 "utc" 0 "gmt" 0 "z" 0 "wet" 0 "bst" 1 "cet" 1 "cest" 2 "eet" 2 "eest" 3
   "est" -5 "edt" -4 "cst" -6 "cdt" -5 "mst" -7 "mdt" -6 "pst" -8 "pdt" -7
   "akst" -9 "akdt" -8 "hst" -10 "jst" 9 "kst" 9 "aest" 10 "aedt" 11 "nzst" 12 "nzdt" 13})

(def ^:private clock
  "A time of day, optionally 12-hour, optionally zoned."
  (str "(\\d{1,2}):(\\d{2})(?::(\\d{2})(?:[.,]\\d+)?)?"
       "(?:\\s*([ap])\\.?m\\.?(?![a-z]))?"
       "(?:\\s*([a-z]+(?:[+-]\\d{1,2}:?\\d{2})?|[+-]\\d{1,2}(?::?\\d{2})?))?"))

(def ^:private weekday "(?:(?:mon|tue|wed|thu|fri|sat|sun)[a-z]*\\.?,?\\s+)?")

(def ^:private rfc-822
  (re-pattern (str "(?i)^(?:[a-z]+,?\\s+)?(\\d{1,2})[\\s-]+([a-z]{3})[a-z]*[\\s-]+(\\d{2,4})"
                   "(?:,?\\s+" clock ")?(?:\\s*\\(.*\\))?$")))

(def ^:private month-first
  (re-pattern (str "(?i)^" weekday "([a-z]{3})[a-z]*\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?,?\\s+(\\d{4})"
                   "(?:,?\\s+(?:at\\s+)?" clock ")?$")))

(def ^:private asctime
  (re-pattern (str "(?i)^" weekday "([a-z]{3})\\s+(\\d{1,2})\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?"
                   "\\s+(?:([a-z]{2,5}|[+-]\\d{4})\\s+)?(\\d{4})$")))

(def ^:private iso-8601
  (re-pattern (str "(?i)^(\\d{4})([-/])(\\d{1,2})\\2(\\d{1,2})(?:(?:t|,?\\s+)" clock ")?$")))

(defn- offset-seconds
  "Seconds east of UTC for a numeric or named zone; unknown names count as UTC."
  [zone]
  (let [zone (str/lower-case (or zone "z"))]
    (if-let [[_ sign h m] (re-find #"([+-])(\d{1,2}):?(\d{2})?$" zone)]
      (* (if (= sign "-") -1 1)
         (+ (* 3600 (parse-long h)) (* 60 (parse-long (or m "0")))))
      (* 3600 (get zone-hours zone 0)))))

(defn- instant-ms
  "The instant for the captured parts of a date, or nil if there is no such
   one. 24:00 is the start of the next day."
  [y mon d h mi s half zone]
  (let [num #(if % (parse-long %) 0)
        h (num h)
        h (if half
            (+ (mod h 12) (if (= "p" (str/lower-case half)) 12 0))
            h)
        midnight? (and (= 24 h) (zero? (num mi)) (zero? (num s)))]
    (try
      (-> (LocalDateTime/of (int y) (int mon) (int (num d)) (int (if midnight? 0 h))
                            (int (num mi)) (int (min (num s) 59)))
          (.plusDays (if midnight? 1 0))
          (.toEpochSecond ZoneOffset/UTC)
          (- (offset-seconds zone))
          (* 1000))
      (catch java.time.DateTimeException _ nil))))

(defn- month [s]
  (months (str/lower-case s)))

(defn- full-year
  "RFC-822 allows two digits."
  [s]
  (let [y (parse-long s)]
    (cond (>= y 100) y (< y 70) (+ 2000 y) :else (+ 1900 y))))

(defn parse-date
  "Reads the date formats feeds actually use: RFC-822, ISO-8601, date only,
   month first, asctime and slashed. Returns nil rather than guessing."
  [s]
  (when s
    (let [s (str/trim s)]
      (or (when-let [[_ y _ mon d h mi sec half zone] (re-matches iso-8601 s)]
            (instant-ms (parse-long y) (parse-long mon) d h mi sec half zone))
          (when-let [[_ d mon y h mi sec half zone] (re-matches rfc-822 s)]
            (when-let [mon (month mon)]
              (instant-ms (full-year y) mon d h mi sec half zone)))
          (when-let [[_ mon d y h mi sec half zone] (re-matches month-first s)]
            (when-let [mon (month mon)]
              (instant-ms (parse-long y) mon d h mi sec half zone)))
          (when-let [[_ mon d h mi sec zone y] (re-matches asctime s)]
            (when-let [mon (month mon)]
              (instant-ms (parse-long y) mon d h mi sec nil zone)))))))
