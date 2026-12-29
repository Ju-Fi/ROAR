(ns op-reader.opml
  "Subscription lists in and out, the portable format every reader speaks."
  (:require [clojure.string :as str])
  (:import (org.jsoup Jsoup)
           (org.jsoup.nodes Element)
           (org.jsoup.parser Parser)))

(defn parse
  "Every outline with a feed address, as {:url :title}, without repeats."
  [s]
  (->> (.select (Jsoup/parse ^String (str s) "" (Parser/xmlParser)) "outline")
       (keep (fn [^Element el]
               (let [attr (fn [wanted]
                            (some #(when (.equalsIgnoreCase ^String wanted (.getKey ^org.jsoup.nodes.Attribute %))
                                     (not-empty (str/trim (.getValue ^org.jsoup.nodes.Attribute %))))
                                  (.attributes el)))]
                 (when-let [url (attr "xmlUrl")]
                   {:url url :title (or (attr "title") (attr "text"))}))))
       (reduce (fn [[seen out] {:keys [url] :as feed}]
                 (if (seen url) [seen out] [(conj seen url) (conj out feed)]))
               [#{} []])
       second))

(defn- escape [s]
  (-> (str s)
      ;; control characters are not allowed in XML at all
      (str/replace #"[\x00-\x08\x0b\x0c\x0e-\x1f]" "")
      (str/escape {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;"})))

(defn emit
  "An OPML 2.0 document listing the feeds."
  [feeds]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
       "<opml version=\"2.0\">\n<head><title>op-reader subscriptions</title></head>\n<body>\n"
       (str/join (for [{:keys [url title site-url]} feeds]
                   (str "<outline type=\"rss\" text=\"" (escape title) "\" title=\"" (escape title)
                        "\" xmlUrl=\"" (escape url) "\""
                        (when site-url (str " htmlUrl=\"" (escape site-url) "\""))
                        "/>\n")))
       "</body>\n</opml>\n"))
