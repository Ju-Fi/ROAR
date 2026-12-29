(ns op-reader.feed
  "RSS 2.0, RSS 1.0, Atom and JSON Feed, read forgivingly."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [op-reader.html :as html]
            [op-reader.time :as time])
  (:import (java.net URI)
           (org.jsoup Jsoup)
           (org.jsoup.nodes Document$OutputSettings Document$OutputSettings$Syntax Element)
           (org.jsoup.parser Parser)))

(defn- resolve-url [base url]
  (when-not (str/blank? url)
    (let [url (str/trim url)]
      (try (str (.resolve (URI. (str base)) (str/replace url " " "%20")))
           (catch Exception _ url)))))

(defn- web-url
  "An absolute http(s) URL or nil; a feed must not smuggle in other schemes."
  [base url]
  (let [u (resolve-url base url)]
    (when (and u (re-find #"(?i)^https?://" u))
      u)))

(defn- tag-name [^Element el]
  (str/lower-case (.tagName el)))

(defn- children
  "Child elements with any of the names, in the order the names are given."
  [^Element el & names]
  (for [n names
        ^Element child (.children el)
        :when (= n (tag-name child))]
    child))

(defn- text-of [^Element el]
  (when el
    (not-empty (str/trim (if (seq (.children el)) (.text el) (.wholeText el))))))

(defn- child-text
  "Text of the first named child that has any."
  [el & names]
  (some text-of (apply children el names)))

(defn- as-html
  "XML writes empty elements as <div />, which an HTML parser would read as
   an unclosed tag."
  [s]
  (-> s
      (str/replace #"<(a|b|div|span|p|i|em|strong|ul|ol|li|td|th|code|pre|sup|sub|table|video|audio|iframe|script|textarea|title|h[1-6])(\s[^<>]*?)?\s*/>"
                   "<$1$2></$1>")
      str/trim
      not-empty))

(defn- markup-of
  "HTML carried by an element, whether escaped, in CDATA or inline."
  [^Element el]
  (when el
    (if (seq (.children el)) (as-html (.html el)) (not-empty (str/trim (.wholeText el))))))

(def ^:private literal-angle
  "A < that does not open one of the tags titles really carry: it is text, as
   in Vec<T>."
  #"(?i)<(?!!--|/?(?:a|abbr|acronym|b|big|br|cite|code|del|div|em|font|h[1-6]|i|img|ins|kbd|mark|nobr|p|q|s|small|span|strike|strong|sub|sup|tt|u|var|wbr)[\s/>])")

(defn- plain
  "Titles often carry entities or tags of their own."
  [s]
  (when s
    (not-empty (if (re-find #"[<&]" s)
                 (html/text (str/replace s literal-angle "&lt;"))
                 (str/trim s)))))

(defn- xml-base
  "The base URL in force at an element."
  [^Element el base]
  (reduce (fn [base ^Element e]
            (if (.hasAttr e "xml:base")
              (resolve-url base (.attr e "xml:base"))
              base))
          base
          (reverse (cons el (.parents el)))))

(defn- in-base
  "Content resolved against xml:base when the feed declares one."
  [content ^Element el base]
  (let [local (xml-base el base)]
    (if (and content (not= local base))
      (html/absolutize content local)
      content)))

(defn- fallback-title [content-html]
  (let [words (some-> content-html html/text)]
    (cond
      (str/blank? words) "(untitled)"
      (<= (count words) 60) words
      :else (str (str/replace (subs words 0 60) #"\s+\S*$" "") "…"))))

(defn- finish-post
  "Fills the gaps a post may have. The guid must stay stable between fetches,
   so it never depends on the current time."
  [{:keys [guid url title author published-at content-html tags]}]
  (let [title (or title (fallback-title content-html))]
    {:guid (or guid url (str "hash:" (hash [title published-at (when-not published-at content-html)])))
     :url url
     :title title
     :author author
     :published-at published-at
     :content-html (or content-html "")
     :tags (vec (distinct (remove str/blank? tags)))}))

;; --- RSS 2.0 and RSS 1.0

(defn- rss-post [base ^Element item]
  (let [local (xml-base item base)
        ^Element guid-el (first (children item "guid"))
        guid (text-of guid-el)
        link (or (child-text item "link")
                 (some #(when (contains? #{"" "alternate"} (.attr ^Element % "rel"))
                          (not-empty (.attr ^Element % "href")))
                       (children item "atom:link" "link"))
                 (when (and guid-el (not= "false" (.attr guid-el "isPermaLink"))
                            (re-find #"(?i)^https?://" (str guid)))
                   guid)
                 (not-empty (.attr item "rdf:about")))
        content (or (some markup-of (children item "content:encoded"))
                    (some markup-of (children item "description")))]
    (finish-post
     {:guid (or guid (not-empty (.attr item "rdf:about")))
      :url (web-url local link)
      :title (plain (child-text item "title" "dc:title"))
      :author (plain (child-text item "dc:creator" "author" "itunes:author"))
      :published-at (some time/parse-date
                          (keep text-of (children item "pubdate" "dc:date" "published" "updated" "atom:updated")))
      :content-html (in-base content item base)
      :tags (keep (comp plain text-of) (children item "category" "dc:subject"))})))

(defn- rss [^Element root base]
  (let [channel (or (first (children root "channel")) root)
        items (concat (children channel "item")
                      (when (not= channel root) (children root "item")))]
    {:title (plain (child-text channel "title" "dc:title"))
     :site-url (web-url base (child-text channel "link"))
     :description (plain (child-text channel "description"))
     :updated-at (some time/parse-date
                       (keep text-of (children channel "lastbuilddate" "pubdate" "dc:date")))
     :posts (mapv #(rss-post base %) items)}))

;; --- Atom

(defn- atom-children [el local-name]
  (children el local-name (str "atom:" local-name)))

(defn- atom-first [el & local-names]
  (some #(first (atom-children el %)) local-names))

(defn- atom-link [el base]
  (let [links (atom-children el "link")
        alternate (filter #(contains? #{"" "alternate"} (.attr ^Element % "rel")) links)
        ^Element best (or (first (filter #(str/includes? (.attr ^Element % "type") "html") alternate))
                          (first alternate))]
    (when best
      (web-url (xml-base best base) (.attr best "href")))))

(defn- escape-text [s]
  (str/join (for [paragraph (str/split (str/trim s) #"\n\s*\n")]
              (str "<p>" (str/escape paragraph {\& "&amp;" \< "&lt;" \> "&gt;"}) "</p>"))))

(defn- atom-content
  "HTML from a text construct of type html, xhtml or text."
  [^Element el]
  (when el
    (let [kind (str/lower-case (.attr el "type"))]
      (cond
        (str/includes? kind "xhtml")
        (let [^Element div (first (children el "div" "xhtml:div"))]
          (as-html (.html (or div el))))
        (str/includes? kind "html") (markup-of el)
        :else (some-> (text-of el) escape-text)))))

(defn- atom-author [el]
  (some-> (atom-first el "author") (atom-children "name") first text-of plain))

(defn- atom-post [base feed-author ^Element entry]
  (let [^Element content-el (or (atom-first entry "content") (atom-first entry "summary"))
        content (or (atom-content content-el) (atom-content (atom-first entry "summary")))]
    (finish-post
     {:guid (text-of (atom-first entry "id"))
      :url (atom-link entry base)
      :title (plain (some-> (atom-first entry "title") atom-content))
      :author (or (atom-author entry) feed-author)
      :published-at (some #(some-> (atom-first entry %) text-of time/parse-date)
                          ["published" "issued" "updated" "modified"])
      :content-html (if content-el (in-base content content-el base) content)
      :tags (for [^Element c (atom-children entry "category")]
              (or (not-empty (.attr c "label")) (.attr c "term")))})))

(defn- atom-feed [^Element root base]
  {:title (plain (some-> (atom-first root "title") atom-content))
   :site-url (atom-link root base)
   :description (plain (some-> (atom-first root "subtitle" "tagline") atom-content))
   :updated-at (some-> (atom-first root "updated" "modified") text-of time/parse-date)
   :posts (mapv #(atom-post base (atom-author root) %) (atom-children root "entry"))})

;; --- JSON Feed

(defn- string-of
  "The value if it is a non-blank string. Feeds get types wrong, and one bad
   field must not lose the whole feed."
  [v]
  (when (and (string? v) (not (str/blank? v)))
    v))

(defn- list-of [v]
  (when (sequential? v) v))

(defn- json-post [base item]
  (let [{:strs [id url external_url title content_html content_text summary date_published
                date_modified tags authors author]} item
        content (or (string-of content_html)
                    (some-> (string-of content_text) escape-text)
                    (some-> (string-of summary) escape-text))
        by (or (first (list-of authors)) author)]
    (finish-post
     {:guid (some-> (if (number? id) (str id) id) string-of)
      :url (web-url base (or (string-of url) (string-of external_url)))
      :title (string-of title)
      :author (when (map? by) (string-of (get by "name")))
      :published-at (some (comp time/parse-date string-of) [date_published date_modified])
      :content-html content
      :tags (keep string-of (list-of tags))})))

(defn- json-feed [body base]
  (let [doc (try (json/read-str body) (catch Exception _ nil))]
    (when (and (map? doc) (str/includes? (str (doc "version")) "jsonfeed.org"))
      {:title (string-of (doc "title"))
       :site-url (web-url base (string-of (doc "home_page_url")))
       :description (string-of (doc "description"))
       :posts (mapv #(json-post base %) (filter map? (list-of (doc "items"))))})))

(defn- xml-document [body base]
  (let [doc (Jsoup/parse ^String body (str base) (Parser/xmlParser))]
    ;; inner HTML must come out as HTML, or <div/> swallows its siblings
    (.outputSettings doc (-> (Document$OutputSettings.)
                             (.syntax Document$OutputSettings$Syntax/html)
                             (.prettyPrint false)))
    doc))

(defn parse
  "{:title :site-url :description :posts [...]}, plus :updated-at when an XML
   feed dates itself, or nil if `body` is not a feed."
  [body base-url]
  (when body
    (let [body (str/replace body #"^[\ufeff\s]+" "")]
      (if (str/starts-with? body "{")
        (json-feed body base-url)
        (when-let [^Element root (first (.children ^Element (xml-document body base-url)))]
          (case (tag-name root)
            ("rss" "rdf:rdf") (rss root base-url)
            ("feed" "atom:feed") (atom-feed root base-url)
            nil))))))

(def ^:private feed-type #"(?i)application/(rss\+xml|atom\+xml|feed\+json|rdf\+xml)|text/xml|application/xml")

(defn discover
  "Feed addresses a page advertises, comment feeds last."
  [html base-url]
  (->> (.select (Jsoup/parse ^String (str html) (str base-url)) "link[rel~=(?i)alternate][type][href]")
       (filter (fn [^Element el] (re-matches feed-type (str/trim (.attr el "type")))))
       (sort-by (fn [^Element el]
                  (if (re-find #"(?i)comment" (str (.attr el "title") " " (.attr el "href"))) 1 0)))
       (keep (fn [^Element el] (web-url base-url (.attr el "href"))))
       distinct
       vec))
