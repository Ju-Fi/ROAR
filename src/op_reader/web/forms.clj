(ns op-reader.web.forms
  "Getting blogs in (Add, share, search results), settings, and dead ends."
  (:require [clojure.string :as str]
            [op-reader.web.ui :as ui])
  (:import (java.net URLEncoder)))

(defn- encode [s]
  (URLEncoder/encode (str s) "UTF-8"))

(defn bookmarklet
  "The one deliberate javascript: link. It runs on other sites, so our CSP does
   not apply to it."
  [origin token]
  (str "javascript:location.href='" origin "/share/" token
       "?url='+encodeURIComponent(location.href)"))

(defn add
  "Easiest way first: share, then search or paste, then OPML."
  [origin token]
  (ui/page
   {:title "Add a blog" :active :add}
   [:h1 "Add a blog"]
   [:section.easy
    [:h2 "From your browser"]
    [:p "Drag this button to your bookmarks bar, then click it on any blog to subscribe."]
    [:p [:a.bookmarklet {:href (bookmarklet origin token)
                         :data-bookmarklet (str "/share/" token)
                         :draggable "true"}
         "+ op-reader"]]
    [:details
     [:summary "On your phone"]
     [:p "Open op-reader in your phone’s browser and choose " [:em "Install app"] " or "
      [:em "Add to Home screen"] ". On Android, op-reader then appears in the share sheet, so you can share any page straight to it."]
     [:p "Phones only allow this over HTTPS, and your phone has to be able to reach this computer. A private network such as a tailnet works, as does a reverse proxy. Either way, start op-reader with "
      [:code "--allow-host"] " and the name you use."]
     [:p "iPhones don’t let web apps into the share sheet. A Shortcut that receives a web address and opens "
      [:code.url (str origin "/share/" token "?url=")] " followed by that address does the same job."]
     [:p.muted "That address contains your private key, so keep it to yourself."]]]
   [:section
    [:h2 "Search or paste"]
    [:p "Type a blog’s name, or paste the address of any page on it."]
    (ui/search-form {:placeholder "Name or address"})]
   [:section
    [:h2 "Import from another reader"]
    [:p "Most readers can export your subscriptions as an OPML file. Choose that file here."]
    [:p [:input {:type "file" :data-import true :accept ".opml,.xml,text/xml,text/x-opml"
                 :aria-label "OPML file"}]]
    [:p {:data-import-result true :role "status"}]]))

(defn settings
  "Three knobs; each saves as soon as it changes."
  [{:keys [slider posts-per-feed threshold]}]
  (ui/page
   {:title "Settings" :active :settings}
   [:h1 "Settings"]
   [:section
    [:h2 [:label {:for "slider"} "Suggestions"]]
    [:p.muted "Predicted scores can lean on your ☺ and ☹, or on which posts you open and finish."]
    [:input#slider {:type "range" :min 0 :max 1 :step 0.05 :value slider :data-setting "slider"}]
    [:p.ends [:span "what I say I like"] [:span "what I actually read"]]]
   [:section
    [:h2 [:label {:for "ppf"} "Posts per blog on the Menu"]]
    [:input#ppf {:type "number" :min 1 :max 20 :step 1 :value posts-per-feed
                 :data-setting "posts-per-feed" :inputmode "numeric"}]]
   [:section
    [:h2 [:label {:for "threshold"} "Banger threshold"]]
    [:p.muted "Blogs set to “bangers only” show posts with at least this predicted score, from 1 to 5."]
    [:input#threshold {:type "number" :min 1 :max 5 :step 0.1 :value threshold
                       :data-setting "threshold" :inputmode "decimal"}]]
   [:section
    [:h2 "Export"]
    [:p [:a {:href "/export.opml" :download "op-reader.opml"} "Download your subscriptions"]
     " as an OPML file, which other readers can import."]]))

(defn- subscribe-link
  "Works without the script by going through the share route; the script
   upgrades it to a JSON request."
  [token url label]
  [:a.button {:href (str "/share/" token "?url=" (encode url)) :data-subscribe url} label])

(defn looks-like-address?
  "Whether a query is more likely a URL or bare domain than words."
  [q]
  (boolean (re-find #"(?i)^(https?://\S+|([\p{L}\p{N}-]+\.)+\p{L}{2,}(/\S*)?)$" (str/trim (str q)))))

(defn search
  "Full results page, the no-script fallback for the typeahead."
  [now token q {:keys [feeds posts directory]}]
  (ui/page
   {:title "Search" :q q}
   [:h1 "Search"]
   (when (looks-like-address? q)
     [:p (subscribe-link token (str/trim q) (str "Subscribe to " (str/trim q)))])
   (when (seq feeds)
     [:section
      [:h2 "Blogs"]
      [:ul.results (for [f feeds] [:li [:a {:href (str "/feed/" (:id f))} (ui/feed-name f)]])]])
   (when (seq posts)
     [:section
      [:h2 "Posts"]
      [:ul.posts
       (for [p posts]
         (ui/post-row now p [:span.byline (:feed-title p)]))]])
   (when (seq directory)
     [:section
      [:h2 "Blogs you don’t subscribe to"]
      [:ul.results
       (for [{:keys [title url site-url]} directory]
         [:li [:span title] " " [:span.muted (ui/domain (or site-url url))] " "
          (subscribe-link token url "Subscribe")])]])
   (when-not (or (seq feeds) (seq posts) (seq directory) (looks-like-address? q))
     [:div.empty
      [:p (if (str/blank? q) "Type a name, a few words, or an address." "No results.")]
      [:p "To add a blog, paste the address of any page on it."]])))

(defn share-confirm
  "For a share link with the wrong key: asks first, and only a deliberate click
   in this page can subscribe."
  [url]
  (ui/page
   {:title "Subscribe?"}
   [:h1 "Subscribe to this blog?"]
   [:p "The link you followed doesn’t include your private key, so op-reader is checking with you first."]
   [:p.url (str url)]
   [:p [:button {:type "button" :data-subscribe url} "Subscribe"] " " [:a {:href "/"} "Cancel"]]))

(defn message
  "A plain page for errors and dead ends, always with a way onward."
  [title text]
  (ui/page
   {:title title}
   [:h1 title]
   [:p text]
   [:p [:a {:href "/"} "Back to the menu"] " · " [:a {:href "/add"} "Add a blog"]]))
