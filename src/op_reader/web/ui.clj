(ns op-reader.web.ui
  "Page shell and the small components every view shares."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [op-reader.app :as app]
            [op-reader.time :as time]))

(def levels
  "Level keys and labels, in the order the design lists them."
  (mapv (juxt identity app/level-labels) ["always" "batch" "bangers" "sometimes"]))

(def auto-label "let op-reader decide")

(defn web-url
  "The URL if it is plain http(s), else nil. Feed data is hostile, so nothing
   else from a feed may become an href."
  [u]
  (when (and (string? u) (re-find #"(?i)^https?://[^\s]+$" u))
    u))

(defn domain
  "Host name of a URL without www, for telling blogs apart; nil if there is none."
  [u]
  (some-> (web-url u)
          (->> (re-find #"(?i)^https?://(?:www\.)?([^/?#:]+)"))
          second))

(defn feed-name
  "A blog's display name, falling back to its domain so a row is never blank."
  [{:keys [title url site-url]}]
  (or (not-empty (str/trim (str title)))
      (domain site-url)
      (domain url)
      "Untitled blog"))

(defn post-title
  "A post's display title; some feeds publish none."
  [{:keys [title]}]
  (or (not-empty (str/trim (str title))) "Untitled post"))

(defn age
  "Compact age of a timestamp, nil when unknown."
  [now ms]
  (when ms (time/ago now ms)))

(defn age-tag
  "The compact age, with the full date on hover; nil when unknown."
  [now ms]
  (when ms
    [:time {:datetime (str (java.time.Instant/ofEpochMilli ms)) :title (time/full ms)}
     (time/ago now ms)]))

(def ^:private face-kinds
  [[1 "☺\uFE0E" "I liked this"]
   [-1 "☹\uFE0E" "Not for me"]])

(defn faces
  "The ☺ / ☹ pair. Pressing the active one again clears the rating, so the
   state lives in aria-pressed where both the script and screen readers see it."
  [{:keys [id rating]}]
  [:span.faces {:data-post id}
   (for [[v glyph label] face-kinds]
     [:button.face {:type "button"
                    :data-rate v
                    :aria-pressed (str (= v rating))
                    :aria-label label
                    :title label}
      glyph])])

(defn post-row
  "One `· Title [3h]` line. Opened posts stay, only greyed."
  [now {:keys [id opened-at published-at] :as post} & extra]
  [:li.row {:class (when opened-at "opened")}
   [:span.line
    [:a.title {:href (str "/post/" id)} (post-title post)]
    (when-let [a (age-tag now published-at)]
      [:span.age " [" a "]"])
    (when opened-at [:span.sr-only " (opened)"])]
   (faces post)
   extra])

(defn initial
  "The letter on a blog's tile."
  [feed]
  (let [s (str/replace (feed-name feed) #"^(?i)the\s+|^[^\p{L}\p{N}]+" "")
        s (if (str/blank? s) (feed-name feed) s)]
    (str/upper-case (subs s 0 (Character/charCount (.codePointAt ^String s 0))))))

(defn colour-class
  "A blog keeps its colour for life, so it is derived from the id."
  [{:keys [id]}]
  (str "c" (mod (or id 0) 4)))

(defn search-form
  "Search box that also takes addresses; a plain GET form until the script
   upgrades it with typeahead."
  [{:keys [q placeholder]}]
  [:form.search {:action "/search" :method "get" :role "search" :data-search true}
   [:input {:type "search"
            :name "q"
            :value q
            :placeholder placeholder
            :aria-label "Search blogs and posts, or paste an address"
            :autocomplete "off"
            :autocapitalize "off"
            :spellcheck "false"}]])

(defn- asset-version
  "Changes whenever the stylesheet or script do, so browsers can cache hard."
  []
  (transduce (map (fn [path]
                    (if-let [r (io/resource path)]
                      (.getLastModified (.openConnection r))
                      0)))
             max
             0
             ["public/app.css" "public/app.js"]))

(def ^:private nav-items
  [[:menu "/" "Menu"]
   [:shelves "/shelves" "Shelves"]
   [:picks "/picks" "Picks"]
   [:levels "/levels" "Levels"]
   [:add "/add" "Add"]
   [:settings "/settings" "Settings"]])

(defn page
  "A whole HTML document around `body`. `:math?` pulls in KaTeX, which only the
   reader needs."
  [{:keys [title active math? body-class q]} & body]
  (let [v (asset-version)
        asset #(str "/static/" % "?v=" v)]
    (str
     "<!DOCTYPE html>"
     (h/html {:mode :html}
       [:html {:lang "en"}
        [:head
         [:meta {:charset "utf-8"}]
         [:meta {:name "viewport" :content "width=device-width, initial-scale=1, viewport-fit=cover"}]
         [:meta {:name "color-scheme" :content "light dark"}]
         [:meta {:name "theme-color" :media "(prefers-color-scheme: light)" :content "#fbfaf7"}]
         [:meta {:name "theme-color" :media "(prefers-color-scheme: dark)" :content "#16171a"}]
         [:title (if title (str title " · op-reader") "op-reader")]
         [:link {:rel "icon" :href (asset "icons/icon.svg") :type "image/svg+xml"}]
         [:link {:rel "apple-touch-icon" :href (asset "icons/icon.svg")}]
         [:link {:rel "manifest" :href "/manifest.webmanifest"}]
         (when math? [:link {:rel "stylesheet" :href (asset "vendor/katex/katex.min.css")}])
         [:link {:rel "stylesheet" :href (asset "app.css")}]
         (when math?
           (list [:script {:src (asset "vendor/katex/katex.min.js") :defer true}]
                 [:script {:src (asset "vendor/katex/auto-render.min.js") :defer true}]))
         [:script {:src (asset "app.js") :defer true}]]
        [:body {:class body-class}
         [:a.skip {:href "#main"} "Skip to content"]
         [:header.top
          [:a.brand {:href "/"} "op-reader"]
          [:nav {:aria-label "Views"}
           (for [[k href label] nav-items]
             [:a {:href href :class (name k) :aria-current (when (= k active) "page")} label])]
          (search-form {:q q :placeholder "Search  ( / )"})]
         [:main#main {:tabindex "-1"} body]
         [:div#toasts {:aria-live "polite"}]]]))))
