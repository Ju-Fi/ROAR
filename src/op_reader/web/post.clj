(ns op-reader.web.post
  "The reader."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [op-reader.web.ui :as ui])
  (:import (java.util Locale)))

(defn- resumable?
  "True when there is a saved place other than the very top."
  [position]
  (boolean (and position (not (str/blank? position)) (not= "0:0" position))))

(defn page
  "`body` is reader HTML that has already been sanitised and annotated; it is
   the only raw markup on any page."
  [now {:keys [id feed-id feed-title url author published-at word-count position] :as post} body]
  (let [original (ui/web-url url)]
    (ui/page
     {:title (ui/post-title post) :math? true :body-class "reading"}
     [:article.post {:data-reader id :data-position position}
      [:header#top
       [:p.kicker [:a {:href (str "/feed/" feed-id)} feed-title]]
       [:h1 (ui/post-title post)]
       [:p.muted
        (interpose " · "
                   (remove nil?
                           [(when-not (str/blank? author) author)
                            (ui/age-tag now published-at)
                            (when (and word-count (pos? word-count))
                              [:span {:title (str (String/format Locale/ROOT "%,d" (object-array [(long word-count)]))
                                                  (if (= 1 word-count) " word" " words"))}
                               (str (max 1 (quot (+ word-count 119) 230)) " min read")])
                            (when original
                              [:a {:href original :rel "noreferrer"} "original"])]))]
       (ui/faces post)
       (when (resumable? position)
         [:p.resume [:a {:href "#top" :data-from-top true} "start from the top"]])]
      (if (str/blank? body)
        [:div.body
         [:p "This feed didn’t include the text. "
          (when original [:a {:href original :rel "noreferrer"} "Read it on the site"])]]
        [:div.body (h/raw body)])
      [:footer
       (ui/faces post)
       [:p [:a {:href (str "/feed/" feed-id)} "More from " feed-title]]]])))
