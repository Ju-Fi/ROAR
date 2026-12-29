(ns op-reader.web.feed
  "A single blog: everything it published, what got filtered and why, and the
   controls to change that."
  (:require [op-reader.app :as app]
            [op-reader.web.ui :as ui]
            [op-reader.web.views :as views]))

(defn- rule-data
  "Data attributes from which the script builds the inline rule editor."
  [{:keys [id field op value]}]
  {:data-rule id
   :data-field (name field)
   :data-op (name op)
   :data-value (str value)})

(defn- rule-sentence
  "A rule read back in the same words the builder uses."
  [{:keys [field op value feed-id]}]
  (str (case (name field)
         "title" (str "hide posts whose title contains “" value "”")
         "tags" (str "hide posts tagged " value)
         "author" (str "hide posts by " value)
         "words" (str "only show posts with " (if (= "at-least" (name op)) "at least " "at most ")
                      value " words"))
       (when-not feed-id " (every blog)")))

(defn- reason
  "Why a post is hidden, in blue. Rule reasons open the editor; the others link
   to wherever the cause can be changed."
  [rules-by-id {:keys [kind text rule-id]}]
  (let [rule (rules-by-id rule-id)]
    (cond
      rule [:button.reason (assoc (rule-data rule) :type "button" :aria-expanded "false") text]
      (= "score" (some-> kind name)) [:a.reason {:href "/settings"} text]
      :else [:a.reason {:href "/levels"} text])))

(defn- builder
  "A filter written as a sentence: field, then (for length) an operator, then a value."
  [feed-id tags]
  [:form.builder {:data-rule-form true :data-feed feed-id}
   [:p.sentence
    [:span {:data-lead true} "hide posts"] " "
    [:select {:name "field" :aria-label "What to filter on"}
     [:option {:value "title"} "whose title contains"]
     [:option {:value "tags"} "tagged"]
     [:option {:value "author"} "by"]
     [:option {:value "words"} "with"]] " "
    [:select {:name "op" :aria-label "Comparison" :hidden true}
     [:option {:value "at-least"} "at least"]
     [:option {:value "at-most"} "at most"]] " "
    [:input {:name "value" :required true :aria-label "Value" :autocomplete "off"
             :placeholder "some words"}]
    [:span {:data-suffix true :hidden true} " words"] " "
    [:select {:name "scope" :aria-label "Which blogs"}
     [:option {:value "feed"} "on this blog"]
     [:option {:value "all"} "on every blog"]] " "
    [:button {:type "submit"} "Add filter"]]
   [:datalist#feed-tags (for [t tags] [:option {:value t}])]
   (when (seq tags)
     [:p.tags
      [:span.muted "Tags here: "]
      (for [t (take 12 tags)]
        [:button.tag {:type "button" :data-tag t} t])])])

(defn- manage
  "Rename, level and unsubscribe."
  [{:keys [id level title] :as feed}]
  [:div.manage
   [:label "Show "
    (views/level-select feed level (str "op-reader decides (now: " (app/level-labels level) ")"))]
   [:details
    [:summary "Rename"]
    [:form {:data-rename id}
     [:input {:name "title" :value title :aria-label "New name"}]
     [:button {:type "submit"} "Save"]]]
   [:button.quiet {:type "button" :data-unsubscribe id} "Unsubscribe"]])

(defn- added-banner
  "Shown right after subscribing, with a way straight back out."
  [feed added]
  (case added
    "1" [:p.banner {:role "status"} "Subscribed to " [:strong (ui/feed-name feed)] ". "
         [:button {:type "button" :data-unsubscribe (:id feed)} "Undo"]]
    "0" [:p.banner {:role "status"} "You already subscribe to " [:strong (ui/feed-name feed)] "."]
    nil))

(defn page
  "`added` is the query flag set by the subscribe redirect."
  [now {:keys [feed visible filtered rules tags]} added]
  (let [rules-by-id (into {} (map (juxt :id identity)) rules)
        site (ui/web-url (:site-url feed))]
    (ui/page
     {:title (ui/feed-name feed)}
     (added-banner feed added)
     [:header.blog-head
      [:h1 (ui/feed-name feed)]
      (when (seq (:description feed)) [:p.lede (:description feed)])
      [:p.muted
       (when site [:a {:href site :rel "noreferrer"} (ui/domain site)])
       (when-let [a (ui/age now (:last-published-at feed))]
         (list (when site " · ") "last published "
               (if (= a "now") "just now" (list (ui/age-tag now (:last-published-at feed)) " ago"))))]
      (when (seq (:last-error feed))
        [:p.error "Couldn’t refresh last time: " (:last-error feed)])
      (manage feed)]
     [:section
      [:h2.sr-only "Posts"]
      (cond
        (seq visible) [:ul.posts (for [p visible] (ui/post-row now p))]
        (seq filtered) [:p.muted "All of this blog’s posts are filtered. They’re listed below."]
        :else [:p.muted "No posts yet. op-reader checks for new ones every half hour."])]
     [:section.filters
      [:h2 "Filters"]
      (builder (:id feed) tags)
      (when (seq rules)
        [:ul.rules
         (for [r rules]
           [:li [:button.reason (assoc (rule-data r) :type "button" :aria-expanded "false")
                 (rule-sentence r)]])])]
     (when (seq filtered)
       [:section.filtered
        [:h2 "Filtered"]
        [:ul.posts
         (for [p filtered]
           (ui/post-row now p (some->> (:hidden-reason p) (reason rules-by-id))))]]))))
