(ns op-reader.web.views
  "The reading views: Menu, Shelves, Picks and Levels."
  (:require [op-reader.web.ui :as ui]))

(defn- empty-state [& content]
  [:div.empty content])

(def ^:private no-blogs
  (list [:p "No blogs yet."]
        [:p [:a {:href "/add"} "Add a blog"]]))

(defn menu
  "Blogs by newest visible post, each with its few latest titles. It can be
   empty with blogs added, when everything is filtered or not fetched yet."
  [now entries]
  (ui/page
   {:active :menu}
   [:h1.sr-only "Menu"]
   (if (seq entries)
     (for [{:keys [feed posts]} entries]
       [:section.blog
        [:h2 [:a {:href (str "/feed/" (:id feed))} (ui/feed-name feed)]]
        [:ul.posts (for [p posts] (ui/post-row now p))]])
     (empty-state [:p "No posts to show."]
                  [:p [:a {:href "/add"} "Add a blog"] " and its newest posts will appear here."]))))

(def ^:private marks
  {:new ["new" "published this week"]
   :pick ["pick" "has a post you might like"]})

(defn- tile
  "A tile button followed by its panel. The panel sits in the grid right after
   its tile so it can open in place without any request."
  [now {:keys [id mark posts] :as feed}]
  (let [panel (str "panel-" id)
        [mark-class mark-text] (marks (some-> mark keyword))]
    (list
     [:button.tile {:type "button" :aria-expanded "false" :aria-controls panel}
      [:span.square {:class (ui/colour-class feed) :aria-hidden "true"}
       (ui/initial feed)
       (when mark-class [:span.mark {:class mark-class}])]
      [:span.name (ui/feed-name feed)]
      (when mark-text [:span.sr-only ", " mark-text])]
     [:div.panel {:id panel :hidden true :role "region" :aria-label (ui/feed-name feed)}
      [:h3 [:a {:href (str "/feed/" id)} (ui/feed-name feed)]]
      (if (seq posts)
        [:ul.posts
         (for [p posts]
           (ui/post-row now p (when-let [r (:hidden-reason p)]
                                [:span.reason (:text r)])))]
        [:p.muted "Nothing published yet."])])))

(defn shelves
  "Every blog as a tile, grouped by how much it really gets read."
  [now buckets]
  (ui/page
   {:active :shelves :body-class "wide"}
   [:h1.sr-only "Shelves"]
   (if (some (comp seq :feeds) buckets)
     (list
      (for [{:keys [bucket feeds]} buckets
            :when (seq feeds)]
        [:section.shelf
         [:h2 bucket]
         [:div.tiles (for [f feeds] (tile now f))]])
      [:p.legend.muted
       [:span.mark.new {:aria-hidden "true"}] " published this week   "
       [:span.mark.pick {:aria-hidden "true"}] " has a post you might like"])
     (empty-state no-blogs))))

(defn picks
  "A handful of suggestions, honest about being only that."
  [now posts]
  (ui/page
   {:title "Picks" :active :picks}
   [:h1 "Chef’s choice"]
   [:p.lede "Up to five posts from the last month that you haven’t opened, at most one per blog."]
   (if (seq posts)
     [:ol.picks
      (for [{:keys [id feed-id feed-title opened-at published-at author] :as p} posts]
        [:li.row {:class (when opened-at "opened")}
         [:span.line
          [:a.title {:href (str "/post/" id)} (ui/post-title p)]
          [:span.byline
           [:a {:href (str "/feed/" feed-id)} feed-title]
           (when (seq author) (str " · " author))
           (when-let [a (ui/age-tag now published-at)] (list " · " a))]]
         (ui/faces p)])]
     (empty-state [:p "No suggestions right now."]
                  [:p "Try the " [:a {:href "/shelves"} "shelves"] ", or "
                   [:a {:href "/add"} "add another blog"] "."]))))

(defn level-select
  "Keyboard route to everything dragging does, plus handing control back. While
   op-reader decides, that is what is selected, so that choosing any level,
   the current one included, is a change. `auto-text` is how that choice reads."
  [{:keys [level-source] :as feed} current auto-text]
  (let [auto? (= "auto" (some-> level-source name))]
    [:select.level-select {:data-level-for (:id feed)
                           :aria-label (str "Level for " (ui/feed-name feed))}
     (when auto?
       [:option {:value "auto" :selected true} auto-text])
     (for [[k label] ui/levels]
       [:option {:value k :selected (and (not auto?) (= k current))} label])
     (when-not auto?
       [:option {:value "auto"} ui/auto-label])]))

(defn- chip [level {:keys [id level-source] :as feed}]
  (let [auto? (= "auto" (some-> level-source name))]
    [:li.chip {:data-feed id :class (when auto? "auto")}
     [:span.grip {:aria-hidden "true"} "⠿"]
     [:span.dot {:class (ui/colour-class feed) :aria-hidden "true"} (ui/initial feed)]
     [:a.name {:href (str "/feed/" id) :draggable "false"} (ui/feed-name feed)]
     (level-select feed level "auto")]))

(defn levels
  "Every subscription on one screen, sorted into the four levels."
  [columns]
  (ui/page
   {:title "Levels" :active :levels :body-class "wide"}
   [:h1 "Levels"]
   [:p.lede "Drag a blog to change how much of it you see. op-reader may move the ones marked "
    [:em "auto"] ", at most one level every two weeks, until you choose a level yourself."]
   (when-not (some (comp seq :feeds) columns)
     (empty-state no-blogs))
   (for [{:keys [level label feeds]} columns]
     [:section.level {:data-level level}
      [:h2 label]
      [:ul.chips (for [f feeds] (chip level f))]])))
