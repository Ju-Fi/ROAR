(ns op-reader.html
  "Feed HTML: made safe on the way in, made readable on the way out."
  (:require [clojure.string :as str])
  (:import (java.net URI)
           (org.jsoup Jsoup)
           (org.jsoup.nodes Attribute Document Document$OutputSettings Element Node TextNode)
           (org.jsoup.safety Cleaner Safelist)))

(def ^:private tags
  ["a" "abbr" "acronym" "address" "article" "aside" "audio" "b" "bdi" "bdo" "big" "blockquote"
   "br" "caption" "cite" "code" "col" "colgroup" "dd" "del" "details" "dfn" "div" "dl" "dt" "em"
   "figcaption" "figure" "footer" "h1" "h2" "h3" "h4" "h5" "h6" "header" "hr" "i" "img" "ins"
   "kbd" "li" "main" "mark" "nav" "ol" "p" "picture" "pre" "q" "rp" "rt" "ruby" "s" "samp"
   "section" "small" "source" "span" "strike" "strong" "sub" "summary" "sup" "table" "tbody" "td"
   "tfoot" "th" "thead" "time" "tr" "track" "tt" "u" "ul" "var" "video" "wbr"
   ;; MathML
   "math" "maction" "menclose" "merror" "mfenced" "mfrac" "mi" "mmultiscripts" "mn" "mo" "mover"
   "mpadded" "mphantom" "mprescripts" "mroot" "mrow" "ms" "mspace" "msqrt" "mstyle" "msub"
   "msubsup" "msup" "mtable" "mtd" "mtext" "mtr" "munder" "munderover" "semantics" "annotation"
   "none"])

(def ^:private attributes
  {":all" ["id" "class" "title" "dir" "lang"]
   "a" ["href" "rel"]
   "img" ["src" "srcset" "sizes" "alt" "width" "height"]
   "source" ["src" "srcset" "sizes" "type" "media"]
   "video" ["src" "poster" "controls" "width" "height" "preload" "loop" "muted" "playsinline"]
   "audio" ["src" "controls" "preload" "loop"]
   "track" ["src" "kind" "srclang" "label" "default"]
   "td" ["colspan" "rowspan" "headers" "align"]
   "th" ["colspan" "rowspan" "headers" "scope" "align"]
   "col" ["span"]
   "colgroup" ["span"]
   "ol" ["start" "reversed" "type"]
   "li" ["value"]
   "blockquote" ["cite"]
   "q" ["cite"]
   "del" ["cite" "datetime"]
   "ins" ["cite" "datetime"]
   "time" ["datetime"]
   "details" ["open"]
   "math" ["display" "alttext" "xmlns"]
   "mi" ["mathvariant"]
   "mo" ["stretchy" "fence" "separator" "lspace" "rspace" "largeop" "movablelimits" "accent"]
   "mover" ["accent"]
   "munder" ["accentunder"]
   "mspace" ["width" "height" "depth"]
   "mstyle" ["displaystyle" "scriptlevel" "mathvariant"]
   "mtable" ["columnalign" "rowspacing" "columnspacing"]
   "mtd" ["columnalign" "columnspan" "rowspan"]
   "mfrac" ["linethickness"]
   "menclose" ["notation"]
   "mfenced" ["open" "close" "separators"]
   "annotation" ["encoding"]})

(def ^:private safelist
  (let [list (-> (Safelist.) (.addTags (into-array String tags)))]
    (doseq [[tag attrs] attributes]
      (.addAttributes list tag (into-array String attrs)))
    list))

(def ^:private url-attributes ["href" "src" "poster" "cite"])

(def ^:private kept-class
  "Feed classes could imitate the app's own, so only the meaningful survive."
  #"(?i).*(foot|^fn|note|ref|math|tex|language-).*")

(def ^:private reserved-classes #{"fn-ref" "table-wrap"})

(defn- unpretty ^Document [^Document doc]
  (.outputSettings doc (.prettyPrint (Document$OutputSettings.) false))
  doc)

(defn- fragment ^Document [html]
  (unpretty (Jsoup/parseBodyFragment (or html ""))))

(defn- escape-char [c]
  (format "%%%02X" (int (first c))))

(defn- escape-url
  "Percent-encodes what browsers accept and java.net.URI refuses: stray percent
   signs, spaces and the like, brackets in a path and a second #."
  [url]
  (let [[_ origin path query fragment]
        (re-matches #"(?s)((?:[a-zA-Z][a-zA-Z0-9+.-]*:)?(?://[^/?#]*)?)([^?#]*)(\?[^#]*)?(?:#(.*))?" url)]
    (-> (str origin
             (str/replace path #"[\[\]]" escape-char)
             query
             (when fragment (str "#" (str/replace fragment "#" "%23"))))
        (str/replace #"%(?![0-9a-fA-F]{2})" "%25")
        (str/replace " " "%20")
        (str/replace #"[\"<>\\^`{|}]" escape-char))))

(defn- resolve-url
  "Absolute form of `url` against `base`, or nil when that cannot be had. A web
   address that stays unparseable is kept as it is rather than lost."
  [base url]
  (let [^String url (escape-url (str/trim url))
        resolved (if (str/blank? base)
                   url
                   (try (str (.resolve (URI. (escape-url base)) url))
                        (catch IllegalArgumentException _ nil)
                        (catch java.net.URISyntaxException _ nil)))
        absolute (or resolved (when (re-find #"(?i)^https?://" url) url))]
    (when (and absolute (re-find #"(?i)^[a-z][a-z0-9+.-]*:" absolute))
      absolute)))

(defn- safe-url
  "The URL as it may be stored for the given use, or nil."
  [base url use]
  (let [url (str/replace url #"[\u0000-\u001f]" "")
        url (str/replace (str/trim url) #"^[\u200b-\u200d\u2060\ufeff]+" "")]
    (cond
      (str/blank? url) nil
      (str/starts-with? url "#") url
      :else (when-let [u (resolve-url base url)]
              (when (or (re-find #"(?i)^https?:" u)
                        (and (= use :link) (re-find #"(?i)^(mailto|ftp):" u))
                        (and (= use :image) (re-find #"(?i)^data:image/(png|jpeg|gif|webp)[;,]" u)))
                u)))))

(defn- safe-srcset
  "Each candidate of a srcset resolved and checked. URLs may contain commas
   (data:, image CDNs), so candidates are read as \"url [descriptor],\"."
  [base value]
  (->> (re-seq #"([^\s,][^\s]*)(\s+[^,]*)?" value)
       (keep (fn [[_ url descriptor]]
               (let [url (str/replace url #",+$" "")]
                 (when-let [u (safe-url base url :image)]
                   (str/trim (str u " " (str/replace (str/trim (or descriptor "")) "," "")))))))
       (str/join ", ")
       not-empty))

(defn- set-or-remove! [^Element el ^String attr value]
  (if value
    (.attr el attr ^String value)
    (.removeAttr el attr)))

(defn- fix-urls! [^Document doc base]
  (doseq [^Element el (.select doc "[href], [src], [poster], [cite]")
          attr url-attributes
          :when (.hasAttr el attr)]
    (let [use (cond
                (and (= attr "href") (= "a" (.normalName el))) :link
                (and (= attr "src") (contains? #{"img" "source"} (.normalName el))) :image
                :else :media)]
      (set-or-remove! el attr (safe-url base (.attr el attr) use))))
  (doseq [^Element el (.select doc "[srcset]")]
    (set-or-remove! el "srcset" (safe-srcset base (.attr el "srcset")))))

(defn absolutize
  "Resolves every URL in a fragment against `base`; feeds with xml:base need
   this before the post's own URL takes over as base."
  [html base]
  (let [doc (fragment html)]
    (fix-urls! doc base)
    (.html (.body doc))))

(defn- host [url]
  (try (.getHost (URI. url)) (catch Exception _ nil)))

(defn- iframes->links!
  "Embeds cannot run here, so offer the reader a way to them instead."
  [^Document doc base]
  (doseq [^Element el (.select doc "iframe, embed")]
    (if-let [url (safe-url base (.attr el "src") :media)]
      (let [link (doto (Element. "a")
                   (.attr "href" ^String url)
                   (.text (str "Embedded content" (when-let [h (host url)] (str " on " h)))))]
        (.replaceWith el (doto (Element. "p") (.appendChild link))))
      (.remove el))))

(defn- filter-classes! [^Document doc]
  (doseq [^Element el (.select doc "[class]")]
    (let [kept (->> (str/split (.attr el "class") #"\s+")
                    (filter #(re-matches kept-class %))
                    (remove reserved-classes))]
      (set-or-remove! el "class" (not-empty (str/join " " kept))))))

(def ^:private max-depth 100)

(defn- flatten-deep!
  "Unwraps elements nested beyond anything a real post does, which would exhaust
   the stack of code that walks them."
  [^Document doc]
  (let [depths (java.util.IdentityHashMap.)]
    ;; parents come first, so an unwrapped element's children are judged again
    (doseq [^Element el (.select (.body doc) "*")]
      (let [depth (inc (long (.getOrDefault depths (.parent el) 0)))]
        (if (> depth max-depth)
          (.unwrap el)
          (.put depths el depth))))))

(defn sanitize
  "Feed HTML reduced to an allow-list, with URLs made absolute against
   `base-url`. Everything stored has been through here."
  [html base-url]
  (let [doc (fragment html)]
    (flatten-deep! doc)
    (iframes->links! doc base-url)
    (.remove (.select doc "script, style, noscript, template, form, svg, object, annotation-xml"))
    ;; old-style <a name=x> anchors are footnote targets too
    (doseq [^Element el (.select doc "a[name]:not([id])")]
      (.attr el "id" (.attr el "name")))
    (fix-urls! doc base-url)
    (filter-classes! doc)
    (let [clean (unpretty (.clean (Cleaner. safelist) doc))]
      (.html (.body clean)))))

;; --- plain text

(def ^:private block-tags
  #{"p" "div" "li" "br" "tr" "td" "th" "h1" "h2" "h3" "h4" "h5" "h6" "blockquote" "pre" "dt" "dd"
    "figcaption" "figure" "table" "ul" "ol" "section" "article" "summary" "details" "caption" "hr"})

(defn text
  "The words of a fragment, spaced where blocks meet."
  [html]
  (let [doc (fragment html)]
    (.remove (.select doc "script, style, annotation"))
    (doseq [^Element el (.select doc "*")
            :when (block-tags (.normalName el))]
      (.prependText el " ")
      (.appendText el " "))
    (-> (.wholeText (.body doc))
        (str/replace #"[\s\u00a0]+" " ")
        str/trim)))

(defn word-count
  "Words that contain a letter or digit."
  ^long [html]
  (count (re-seq #"[^\s\u00a0]*[\p{L}\p{N}][^\s\u00a0]*" (text html))))

;; --- reader rendering

(def ^:private id-prefix "a-")

(def ^:private inline-tags
  #{"a" "span" "sup" "sub" "em" "strong" "b" "i" "small" "u" "code" "abbr" "cite" "mark" "br" "img"})

(defn- page-address
  "What two spellings of a post's address share: everything but the scheme,
   www., a trailing slash, the fragment and tracking parameters."
  [url]
  (-> url
      (str/replace #"#.*$" "")
      (str/replace #"(?i)^https?://(www\.)?" "")
      (str/replace #"(?<=[?&])utm_[^&]*(&|$)" "")
      (str/replace #"[?&]+$" "")
      (str/replace #"/(?=$|\?)" "")))

(defn- in-page-target
  "The fragment a link points at within this post, or nil for other links."
  [post-url href]
  (let [i (str/index-of href "#")]
    (when (and i
               (or (zero? i)
                   (and post-url (= (page-address href) (page-address post-url)))))
      (let [raw (subs href (inc i))]
        (when (seq raw)
          (try (java.net.URLDecoder/decode (str/replace raw "+" "%2B") "UTF-8")
               (catch IllegalArgumentException _ raw)))))))

(def ^:private footnote-ish #"(?i)foot|fnref|fn-ref|noteref|(^|[\s_:-])fn([\s_:\d-]|$)|^(fn|note)\d")
(def ^:private ref-marker #"^\s*[\[(]?\s*(\d{1,3}|\*{1,3}|†|‡|§)\s*[\])]?\s*$")
(def ^:private return-target #"(?i)fnref|ftnref|footnote-?ref|footnote-?anchor|noteref|^fn-?ref|backref|backlink")

(defn- footnote-ref?
  "Whether an in-page link looks like it cites a note rather than, say, a
   section or the way back from a note."
  [^Element a target-id]
  (let [^Element parent (.parent a)
        ^Element sup (cond
                       (= "sup" (.normalName parent)) parent
                       :else (.closest a "sup"))
        hints (str/join " " (for [^Element el [a sup]
                                  :when el
                                  attr ["class" "rel" "id"]]
                              (.attr el attr)))
        label (.text a)]
    (and (not (str/includes? label "↩"))
         (not (re-find #"(?i)backref|backlink|footnote-back" hints))
         (not (re-find return-target target-id))
         (boolean (or sup
                      (seq (.select a "sup"))
                      (re-matches ref-marker label)
                      (re-find footnote-ish hints)
                      (re-find footnote-ish target-id))))))

(defn- within?
  "Whether `node` is `ancestor` or somewhere inside it."
  [^Node node ^Node ancestor]
  (loop [n node]
    (cond
      (nil? n) false
      (identical? n ancestor) true
      :else (recur (.parentNode n)))))

(defn- br? [node]
  (and (instance? Element node) (= "br" (.normalName ^Element node))))

(defn- blank-node? [node]
  (and (instance? TextNode node) (str/blank? (.getWholeText ^TextNode node))))

(defn- wrap-note!
  "Moves a run of siblings into a span, without the line breaks that end it.
   The span is marked so that the reader takes it as the whole note."
  ^Element [nodes]
  (let [nodes (reverse (drop-while #(or (br? %) (blank-node? %)) (reverse nodes)))
        span (doto (Element. "span") (.attr "data-fn-note" ""))]
    (.before ^Node (first nodes) ^Node span)
    (doseq [^Node node nodes]
      (.appendChild span node))
    span))

(defn- opening-bracket!
  "If the text before `node` ends in an opening bracket, splits that off and
   returns it, since it belongs to the marker."
  [^Node node]
  (let [before (.previousSibling node)]
    (when (instance? TextNode before)
      (let [whole (.getWholeText ^TextNode before)]
        (when-let [bracket (re-find #"[\[(]\s*$" whole)]
          (if (= (count bracket) (count whole))
            before
            (.splitText ^TextNode before (- (count whole) (count bracket)))))))))

(defn- note-run
  "The siblings making up the note that starts at `start`: up to the next note
   anchor, an empty line or the end of the block."
  [^Node start anchors]
  (let [ends? (fn [^Node node] (some #(within? % node) anchors))]
    (loop [node start, run [], breaks 0]
      (cond
        (or (nil? node) (= 2 breaks)) run
        (and (seq run) (ends? node))
        (let [^Node tail (peek run)]
          ;; the next marker's "[" is not ours, whether or not it has a text
          ;; node to itself
          (if (identical? (opening-bracket! node) tail) (pop run) run))
        :else (recur (.nextSibling node)
                     (conj run node)
                     (cond (br? node) (inc breaks) (blank-node? node) breaks :else 0))))))

(defn- wrap-from-anchor!
  "Gives a note that shares its block with other things an element of its own."
  [^Element target anchors]
  (let [^Element start (loop [^Element el target]
                         (let [parent (.parent el)]
                           (if (inline-tags (.normalName parent)) (recur parent) el)))
        start (or (opening-bracket! start) start)
        run (note-run start (remove #(identical? % target) anchors))]
    (if (every? #(or (br? %) (blank-node? %)) run)
      target
      (let [span (wrap-note! run)
            id (.id target)]
        (.removeAttr target "id")
        (.attr span "id" id)
        span))))

(defn- popover-target
  "The element whose content the popover should show. Empty anchors and inline
   elements hand their id to the block around (or after) them, unless that block
   also holds the reference or another note. `refs` cite this target; `anchors`
   are every note's."
  ^Element [^Element target refs anchors]
  (if-not (or (inline-tags (.normalName target)) (str/blank? (.text target)))
    target
    (let [enclosing (loop [^Element el (.parent target)]
                      (cond
                        (or (nil? el) (= "body" (.normalName el))) nil
                        (inline-tags (.normalName el)) (recur (.parent el))
                        :else el))
          ^Element block (or enclosing
                             (when-let [^Element sibling (.nextElementSibling target)]
                               (when-not (inline-tags (.normalName sibling))
                                 sibling)))
          crowded? (and enclosing
                        (some #(within? % enclosing)
                              (concat refs (remove #(identical? % target) anchors))))]
      (cond
        (or crowded? (nil? block)) (wrap-from-anchor! target anchors)
        (str/blank? (.text block)) target
        (seq (.id block)) block
        :else (let [id (.id target)]
                (.removeAttr target "id")
                (.attr block "id" id)
                block)))))

(defn- mark-ref! [^Element a target-id]
  (-> a
      (.addClass "fn-ref")
      (.attr "data-fn" ^String target-id)
      (.attr "href" (str "#" target-id))))

(defn- in-page-link
  "A link with what it points at, if that is inside this post."
  [by-id post-url ^Element a]
  (let [href (.attr a "href")
        fragment-id (in-page-target post-url href)
        target-id (some->> fragment-id (str id-prefix))
        ^Element target (by-id target-id)]
    {:a a
     :href href
     :target-id target-id
     :target target
     :cites? (boolean (and target (footnote-ref? a fragment-id)))}))

(defn- link-anchors!
  "Points in-page links at the prefixed ids, annotates footnote references and
   marks the links leading back from a note, which popovers leave out."
  [^Document doc post-url]
  (let [by-id (into {} (for [^Element el (.select doc "[id]")] [(.id el) el]))
        links (mapv #(in-page-link by-id post-url %) (.select doc "a[href]"))
        citing (reduce (fn [m {:keys [a target cites?]}]
                         (cond-> m cites? (update target (fnil conj []) a)))
                       {}
                       links)
        anchors (distinct (concat (keys citing)
                                  (remove #(str/blank? (.text ^Element %))
                                          (.select doc "a[id]:not([href])"))))]
    (reduce
     (fn [notes {:keys [^Element a ^String href target-id ^Element target cites?]}]
       (let [back? (and target
                        (some (fn [[note refs]]
                                (and (within? a note) (some #(within? % target) refs)))
                              notes))]
         (cond
           back? (do (-> a (.attr "href" (str "#" target-id)) (.attr "data-fn-back" ""))
                     notes)
           cites? (let [refs (citing target)
                        ;; a second reference finds the note already made
                        note (or (some (fn [[note known]] (when (= refs known) note)) notes)
                                 (popover-target target refs anchors))]
                    (mark-ref! a (.id ^Element note))
                    (conj notes [note refs]))
           :else (do (cond
                       target (.attr a "href" (str "#" target-id))
                       (str/starts-with? href "#") (.attr a "href" (str "#" id-prefix (subs href 1)))
                       (re-find #"(?i)^https?:" href) (-> a
                                                          (.attr "target" "_blank")
                                                          (.attr "rel" "noopener noreferrer")))
                     notes))))
     []
     links)))

(def ^:private notes-heading #"(?i)^\s*(foot\s?notes?|end\s?notes?|notes?)\s*:?\s*$")
(def ^:private bracketed-note #"^\s*\[(\d{1,3})\]")
(def ^:private dotted-note #"^\s*(\d{1,3})[.)]\s")

(defn- text-nodes
  "Text outside links and code, in document order. Iterative, because feeds
   choose how deep to nest."
  [^Node root]
  (loop [stack [root], found []]
    (if-let [^Node node (peek stack)]
      (let [stack (pop stack)]
        (cond
          (instance? TextNode node) (recur stack (conj found node))
          (and (instance? Element node)
               (contains? #{"a" "code" "pre" "math"} (.normalName ^Element node))) (recur stack found)
          :else (recur (into stack (rseq (vec (.childNodes node)))) found)))
      found)))

(defn- split-lines!
  "When one block holds several notes on lines of their own, gives each a span
   and returns them as {number span}; otherwise nil."
  [^Element el pattern]
  (let [nodes (vec (.childNodes el))
        number (fn [node]
                 (second (re-find pattern (cond
                                            (instance? TextNode node) (.getWholeText ^TextNode node)
                                            (instance? Element node) (.text ^Element node)
                                            :else ""))))
        starts (vec (for [i (range (count nodes))
                          :when (and (or (zero? i) (br? (nodes (dec i))))
                                     (number (nodes i)))]
                      i))]
    (when (and (< 1 (count starts))
               (every? blank-node? (take (first starts) nodes)))
      (into {}
            (for [[from to] (map vector starts (concat (rest starts) [(count nodes)]))]
              [(number (nodes from)) (wrap-note! (subvec nodes from to))])))))

(defn- plain-notes!
  "Elements that define plain-text footnotes, as {number element}: paragraphs
   starting \"[1]\", or \"1.\" and list items under a notes heading."
  [^Document doc]
  (loop [[^Element el & more :as els] (seq (.select doc "h1, h2, h3, h4, h5, h6, p, li, div"))
         under-heading false
         notes {}]
    (if-not els
      notes
      (let [label (.text el)
            heading? (and (re-matches notes-heading label)
                          (contains? #{"h1" "h2" "h3" "h4" "h5" "h6" "p"} (.normalName el)))
            [_ bracketed] (re-find bracketed-note label)
            [_ dotted] (when under-heading (re-find dotted-note label))
            item (when (and under-heading (= "li" (.normalName el))
                            (= "ol" (.normalName (.parent el))))
                   (str (+ (or (parse-long (.attr (.parent el) "start")) 1)
                           (.elementSiblingIndex el))))
            number (or bracketed dotted item)]
        (recur more
               (boolean (or under-heading heading?))
               (if (and number (not= "div" (.normalName el)))
                 ;; the first definition of a number wins
                 (merge (or (split-lines! el (if bracketed bracketed-note dotted-note))
                            {number el})
                        notes)
                 notes))))))

(defn- annotate-plain-refs!
  "Turns bare [1] markers that precede their note into footnote references."
  [^Document doc]
  (let [notes (plain-notes! doc)]
    (when (seq notes)
      (let [order (into {} (map-indexed (fn [i el] [el i]) (.getAllElements (.body doc))))]
        (doseq [^TextNode node (text-nodes (.body doc))
                :let [whole (.getWholeText node)]
                :when (re-find #"\[\d{1,3}\]" whole)]
          (let [^Element parent (.parent node)
                matcher (re-matcher #"\[(\d{1,3})\]" whole)
                pieces (loop [from 0, pieces []]
                         (if (.find matcher)
                           (let [^Element note (notes (.group matcher 1))]
                             ;; only markers in blocks before the note, and outside it
                             (if (and note
                                      (< (order parent) (order note))
                                      (not (some #{note} (cons parent (.parents parent)))))
                               (let [^String id (or (not-empty (.id note))
                                                    (str id-prefix "fnt-" (.group matcher 1)))
                                     link (doto (Element. "a") (.text (.group matcher)))]
                                 (.attr note "id" id)
                                 (mark-ref! link id)
                                 (recur (.end matcher)
                                        (conj pieces (TextNode. (subs whole from (.start matcher))) link)))
                               (recur from pieces)))
                           (when (seq pieces)
                             (conj pieces (TextNode. (subs whole from))))))]
            (when pieces
              (doseq [^Node piece pieces]
                (.before node piece))
              (.remove node))))))))

(defn render
  "Stored HTML as the reader shows it: ids prefixed so they cannot collide
   with the page's, footnote references annotated, tables wrapped, images lazy."
  [html post-url]
  (let [doc (fragment html)]
    (doseq [^Element el (.select doc "[id]")]
      (.attr el "id" (str id-prefix (.id el))))
    (link-anchors! doc post-url)
    (annotate-plain-refs! doc)
    (doseq [^Element table (.select doc "table")]
      (.wrap table "<div class=\"table-wrap\"></div>"))
    (doseq [^Element img (.select doc "img")]
      (-> img
          (.attr "loading" "lazy")
          (.attr "referrerpolicy" "no-referrer")))
    (.html (.body doc))))
