(ns roar.demo
  "An invented blogosphere, so that every feature can be seen without a network."
  (:require [clojure.string :as str]
            [roar.app :as app]
            [roar.curate :as curate]
            [roar.db :as db]))

(def ^:private hour 3600000)
(def ^:private day (* 24 hour))

;; Each post is [age state title options]. Age is in days (fractions allowed).
;; State: nil unread, :read, :liked, :disliked or :skimmed.
(def ^:private blogs
  [{:slug "marginalia-of-mira" :title "Marginalia of Mira Voss" :author "Mira Voss"
    :level "always" :bucket "special friends" :tags ["books" "notes"]
    :paragraphs ["I keep a pencil in every coat pocket, and by spring the margins of whatever I was reading in autumn look like a second book written by a more excitable person."
                 "What interests me is not whether the author was right. It is the moment where I stopped agreeing, and whether I can say what happened just before it."
                 "A friend who binds books for a living tells me that the most annotated copies are the ones that fall apart first. She means this as a warning, but I hear a compliment."
                 "So here is the rule I have settled on: write the objection down badly, at once, and be kinder to it on Sunday."]
    :posts [[0.08 nil "Annotating a book I disagree with" {:showcase true}]
            [6 :liked "The index is the best chapter"]
            [15 :liked "On rereading letters that were not sent to you"]
            [27 :read "A small defence of the footnote"]
            [41 :liked "Why the second edition is always shyer"]
            [63 :read "Library slips as autobiography"]
            [120 :liked "What the translator left in"]
            [400 :read "Pencil or pen"]
            [720 nil "First post: hello, margins"]]}
   {:slug "quillfeather-kitchen" :title "Quillfeather Kitchen" :author "Juniper Hale"
    :level "always" :bucket "special friends" :tags ["cooking"]
    :paragraphs ["The dough was slack, the kitchen was cold, and I had promised bread to people who would notice if it failed."
                 "Weigh the water. I know you have a jug with lines on it; the lines are decorative."
                 "Twenty minutes of rest does more than ten minutes of kneading, which is the best news a tired cook can get."
                 "Serve it warm with too much butter and tell nobody how little work it was."]
    :posts [[0.3 nil "Overnight focaccia for people who forget things"]
            [2.5 :liked "The case for boiling your lemons"]
            [9 :liked "Soup that improves while you ignore it"]
            [17 :read "Salt, late or early"]
            [30 :liked "A lentil dish with no opinions"]
            [52 :liked "Sharpening knives badly is still sharpening"]
            [88 :read "Rhubarb, briefly"]
            [190 nil "The winter pantry list"]]}
   {:slug "slow-signal" :title "The Slow Signal" :author "Tobias Wren"
    :level "always" :bucket "special friends" :tags ["radio" "electronics"]
    :paragraphs ["At the bottom of the noise there is a tone, and if you are patient enough it turns into somebody's weather report from very far away."
                 "The antenna is forty metres of fence wire and one ceramic insulator I am unreasonably fond of."
                 "I logged the signal every night for a month. The pattern follows the sun, lags it slightly, and ignores my schedule entirely."
                 "Next time: a filter made from parts that were definitely intended for something else."]
    :posts [[0.9 nil "Hearing a lighthouse beacon at 400 miles"]
            [8 :liked "Fence-wire antennas, measured properly"]
            [19 :liked "A filter from a dead toaster"]
            [33 :read "Night-time propagation for the impatient"]
            [70 :liked "The quietest hour"]
            [210 :read "Grounding, again"]]}
   {:slug "pebble-commons" :title "The Pebble Commons" :author "Rosa Ibekwe"
    :level "always" :bucket "occasional reads" :tags ["community" "cities"]
    :paragraphs ["Every town has a bench that everyone uses and nobody planned, and you can learn a great deal by sitting on it."
                 "The council measured footfall on the high street. They did not measure lingering, which is the thing shops actually live on."
                 "Bring your questions, grievances and recommendations below. Be decent to each other."
                 "A crossing moved ten metres can change which bakery survives."]
    :posts [[0.2 nil "Open Thread 214"]
            [2 nil "Where do benches come from?"]
            [7 :disliked "Open Thread 213"]
            [12 :liked "The unplanned path across the green"]
            [14 :disliked "Open Thread 212"]
            [21 nil "Open Thread 211"]
            [25 :read "Bus shelters that face the wrong way"]
            [39 :liked "A short history of the corner shop"]
            [60 :read "Who owns a pavement?"]
            [95 nil "Allotment waiting lists, explained"]
            [150 :read "Trees and the price of shade"]
            [330 nil "Notes from a planning meeting"]]}
   {:slug "gadget-hollow" :title "Gadget Hollow" :author "Perrin Blake"
    :level "bangers" :bucket "occasional reads" :tags ["hardware"]
    :paragraphs ["Four screws, two hidden under the rubber feet, and one that exists purely to punish confidence."
                 "Inside is a single board, a battery held by optimism, and a connector rated for about six insertions."
                 "This week brought a pile of announcements, most of which are the same object in a different colour."
                 "If you can replace the switch you can keep this thing alive for a decade."]
    :posts [[0.5 nil "Weekly deals roundup: chargers and cables" {:tags ["deals"]}]
            [1.5 nil "Teardown: a kettle with a surprisingly good hinge" {:tags ["teardown"]}]
            [8 :disliked "Weekly deals roundup: earbuds" {:tags ["deals"]}]
            [15 :disliked "Weekly deals roundup: smart plugs" {:tags ["deals"]}]
            [22 :disliked "Weekly deals roundup: monitors" {:tags ["deals"]}]
            [29 :disliked "Weekly deals roundup: keyboards" {:tags ["deals"]}]
            [18 :liked "Teardown: the radio that refused to die" {:tags ["teardown"]}]
            [44 :liked "Teardown: a mechanical kitchen timer" {:tags ["teardown"]}]
            [90 :read "Teardown: inside a cheap bench supply" {:tags ["teardown"]}]]}
   {:slug "ledger-and-lark" :title "Ledger & Lark" :author "Alice Moreau"
    :level "always" :bucket "occasional reads" :tags ["money"]
    :paragraphs ["A budget is a story you tell about next month, and like most stories it improves when a second person is allowed to interrupt."
                 "The spreadsheet has eleven tabs. Nine of them are apologies."
                 "Inflation is easiest to understand through the price of one sandwich tracked with real devotion."
                 "None of this is advice. It is what I did, including the part that did not work."]
    :posts [[0.04 nil "The sandwich index, year three" {:tags ["economics"]}]
            [4 nil "An annual review of my own bad forecasts"]
            [11 :liked "Splitting bills without a treaty"]
            [16 nil "What interest rates did to my neighbour" {:tags ["economics"]}]
            [23 nil "Guest post: Bob on collectible spoons" {:author "Bob Tannery"}]
            [36 :read "Envelope budgeting, minus envelopes"]
            [75 :read "The emergency fund that was for emergencies"]
            [200 nil "Pensions for people who hate pensions"]]}
   {:slug "moss-and-meridian" :title "Moss & Meridian" :author "Ilse Varga"
    :level "batch" :bucket "occasional reads" :tags ["walking" "nature"]
    :paragraphs ["The map showed a path. The ground showed a confident sheep and a great deal of water."
                 "Moss on the north side is a rumour; moss wherever it is damp is a fact."
                 "I walked for six hours and saw one other person, who was also lost and pretending otherwise."
                 "Take spare socks. This is the whole of my philosophy."]
    :posts [[0.04 nil "Fog on the ridge path" {:fresh true}]
            [9 nil "Counting stiles"]
            [16 :liked "A river that changes its mind"]
            [24 :read "Night walking without drama"]
            [45 :read "Lichen, for beginners"]
            [130 :liked "The long way round the reservoir"]]}
   {:slug "committee-of-one" :title "Committee of One" :author "Dana Okafor"
    :level "batch" :bucket "occasional reads" :tags ["work"]
    :paragraphs ["I have started writing the minutes before the meeting, and the alarming thing is how rarely I need to change them."
                 "A decision nobody can find is a decision that will be made again."
                 "Keep the agenda short enough to be embarrassing."
                 "Then stop, even if there is time left. Especially if there is time left."]
    :posts [[0.02 nil "Meetings that end early" {:fresh true}]
            [3 nil "The memo nobody read"]
            [13 :read "Delegation as a craft"]
            [31 :liked "Three sentences for any status report"]
            [66 nil "On saying no slowly"]
            [140 :read "Offsites, assessed"]]}
   {:slug "the-clockwork-heron" :title "The Clockwork Heron" :author "Sami Duval"
    :level "bangers" :bucket "deep cuts" :tags ["puzzles" "maths"]
    :paragraphs ["Here is a puzzle that looks as if it needs a computer and in fact needs a cup of tea."
                 "Colour the squares. You were going to have to colour the squares eventually."
                 "The answer is seven. The interesting part is why it cannot be six."
                 "Solutions next week, or sooner if somebody is rude about it."]
    :posts [[3 nil "Seven lamps and one switch"]
            [20 nil "A tiling that almost works"]
            [48 :skimmed "Knights on a doughnut"]
            [80 :read "The ferryman's parity"]
            [220 :liked "Coins, weighed twice"]
            [500 nil "Why I set puzzles"]]}
   {:slug "harbour-dispatches" :title "Harbour Dispatches" :author "Noor Castellan"
    :level "sometimes" :bucket "deep cuts" :tags ["shipping" "daily"]
    :paragraphs ["Three arrivals, one departure, and a tug that has been circling since breakfast for reasons of its own."
                 "The crane on berth four is still out of service."
                 "Wind from the west, moderate, smelling of diesel and chips."
                 "That is the whole report."]
    :posts [[0.1 nil "Harbour log, morning tide" {:words 40}]
            [1 nil "Harbour log, a late container ship" {:words 60}]
            [2 nil "Harbour log, fog delays" {:words 45}]
            [5 :skimmed "What a pilot actually does"]
            [12 nil "Harbour log, quiet" {:words 30}]
            [70 :read "The economics of an empty container" {:tags ["economics"]}]]}
   {:slug "tin-roof-theory" :title "Tin Roof Theory" :author "Kofi Armah"
    :level "always" :bucket "deep cuts" :tags ["philosophy"]
    :paragraphs ["Suppose two people agree on every fact and still quarrel. It is tempting to say one of them has made a mistake."
                 "I want to resist this, not because all views are equal, but because the quarrel may be about which facts to look at first."
                 "Consider the case of the leaking roof, which I did not invent for the occasion; it was dripping on me."
                 "The objection is obvious and I do not have a good answer to it yet."]
    :posts [[10 nil "Sponsored: a word from a mattress company" {:words 120}]
            [14 nil "Disagreement without error" {:words 4200}]
            [40 nil "Promises to the absent" {:words 3600}]
            [110 :skimmed "Is a heap a kind of agreement?" {:words 1800}]
            [300 nil "Rain as an argument" {:words 700}]]}
   {:slug "lantern-yard" :title "Lantern Yard" :author "Beatrix Holm"
    :level "sometimes" :bucket "fond memories" :tags ["theatre"]
    :paragraphs ["The lights failed in the second act and it was, I regret to say, an improvement."
                 "Amateur theatre runs on tape, favours and one person who knows where the ladder is."
                 "We open on Friday whether or not the door is attached."
                 "Come anyway."]
    :posts [[25 nil "Spring programme announced"]
            [230 :liked "The door that would not open"]
            [290 :liked "Prompting from the wings"]
            [360 :read "Costumes made of curtains"]
            [640 :liked "Our first disaster"]]}
   {:slug "old-compiler-club" :title "Old Compiler Club" :author "Wendell Price"
    :level "always" :bucket "fond memories" :tags ["programming"]
    :paragraphs ["The whole parser fits on two screens if you are willing to be a little unfair to error messages."
                 "Peephole optimisation is tidying up after yourself, one pair of instructions at a time."
                 "I found the bug by printing the tree, which is what I should have done on the first evening."
                 "Source code to follow once it is less embarrassing."]
    :posts [[200 nil "Register allocation by guessing"]
            [260 :liked "A lexer in one afternoon"]
            [310 :liked "Tail calls and their discontents"]
            [420 :read "The smallest useful type checker"]
            [700 :liked "Why compile anything?"]]}
   {:slug "paper-moth" :title "Paper Moth" :author "Yuki Sand"
    :level "always" :bucket "fond memories" :tags ["drawing"]
    :error "paper-moth.example.com had a server error (503). Try again later."
    :paragraphs ["I drew the same teapot every day for a month and it never once held still."
                 "Cheap paper makes you brave."
                 "The trick with hands is to stop believing they are special."
                 "Scans below, smudges included."]
    :posts [[410 :liked "Thirty teapots"]
            [450 :liked "Ink that bleeds nicely"]
            [520 :read "Sketching on trains"]
            [730 :liked "A moth, mostly"]]}])

(def ^:private showcase-html
  (str
   "<p>Some books deserve an argument in the margin.<sup><a href=\"#fn1\" id=\"ref1\">1</a></sup> This one got several, and I have tried to reproduce them here with as little tidying as I can bear.</p>"
   "<h2>How often I object</h2>"
   "<p>I counted my marginal notes by chapter and by mood. The table is wider than is polite.<sup><a href=\"#fn2\" id=\"ref2\">2</a></sup></p>"
   "<table><caption>Marginal notes by chapter</caption><thead><tr><th>Chapter</th><th>Pages</th><th>Agreed</th><th>Disagreed</th><th>Question marks</th><th>Exclamations</th><th>Coffee stains</th><th>Verdict</th></tr></thead><tbody>"
   (str/join (for [n (range 1 13)]
               (str "<tr><td>" n ". Of " (nth ["beginnings" "evidence" "habit" "weather" "money" "names"
                                                "distance" "repair" "luck" "silence" "maps" "endings"] (dec n))
                    "</td><td>" (+ 14 (mod (* n 7) 23)) "</td><td>" (mod (* n 5) 9) "</td><td>" (mod (* n 3) 8)
                    "</td><td>" (mod (* n 11) 6) "</td><td>" (mod n 4) "</td><td>" (mod (* n 2) 3)
                    "</td><td>" (nth ["fair" "doubtful" "lovely"] (mod n 3)) "</td></tr>")))
   "</tbody><tfoot><tr><th colspan=\"2\">All chapters</th><td colspan=\"6\">more disagreement than I remembered</td></tr></tfoot></table>"
   "<h2>A little arithmetic</h2>"
   "<p>If each objection survives until Sunday with probability \\(p\\), then after \\(n\\) objections the number I still hold is, on average, \\(np\\). The variance is what keeps me humble:</p>"
   "<p>$$\\operatorname{Var}(X) = np(1-p)$$</p>"
   "<p>\\[ \\Pr(X = 0) = (1-p)^n \\]</p>"
   "<p>For browsers that prefer their own mathematics, the same mean in MathML: <math display=\"block\"><mrow><mi>E</mi><mo>[</mo><mi>X</mi><mo>]</mo><mo>=</mo><munderover><mo>&#8721;</mo><mrow><mi>i</mi><mo>=</mo><mn>1</mn></mrow><mi>n</mi></munderover><msub><mi>p</mi><mi>i</mi></msub></mrow></math></p>"
   "<h2>What the margin said</h2>"
   "<blockquote><p>The author writes that attention cannot be divided.</p><blockquote><p>A previous owner wrote underneath: <em>then how did you write this with three children?</em></p><blockquote><p>And below that, in a third hand: <strong>badly</strong>.</p></blockquote></blockquote></blockquote>"
   "<ul><li>Objections I kept<ul><li>the one about memory<ul><li>and its awkward corollary</li><li>which I now half believe</li></ul></li><li>the one about maps</li></ul></li><li>Objections I withdrew<ol><li>anything written after midnight</li><li>anything with two exclamation marks</li></ol></li></ul>"
   "<details><summary>The longest note, for the determined</summary><p>It begins on page 88, continues up the outer margin, crosses the running head and finishes on a bus ticket which I have since lost. I remember it as devastating.<sup><a href=\"#fn3\" id=\"ref3\">3</a></sup></p></details>"
   (str/join (for [[heading body] [["On being wrong slowly" "The pleasure of disagreeing with a dead author is that there is no hurry. The reply will not come this week, so I can afford to discover on the train that my objection was mostly a mood, and that the sentence I had marked so fiercely was doing something modest and sensible."]
                                   ["On being right too quickly" "The notes I trust least are the ones that arrived fully formed. They are usually things I already believed, wearing the chapter as a costume. A good objection tends to limp in, badly spelled, and improve over several days."]
                                   ["Lending the book" "When a friend borrows an annotated copy they read two books at once, and they are under no obligation to like either. One returned mine with a third layer of comments, chiefly about my handwriting, and it is now my favourite object in the house."]
                                   ["What to do on Sunday" "Read the margins without the page. Anything that still makes sense on its own gets copied into a notebook. Anything that does not is left where it lies, as a record of a person who was briefly very sure."]]]
               (str "<h2>" heading "</h2>" (str/join (repeat 3 (str "<p>" body "</p>"))))))
   "<hr><div class=\"footnotes\"><ol>"
   "<li id=\"fn1\"><p>I will not name it. The author has a large and patient family. <a href=\"#ref1\">↩</a></p></li>"
   "<li id=\"fn2\"><p>Coffee stains are counted once per page, however generous. <a href=\"#ref2\">↩</a></p></li>"
   "<li id=\"fn3\"><p>Devastating is a strong word, and the ticket cannot defend itself. <a href=\"#ref3\">↩</a></p></li>"
   "</ol></div>"))

(defn- body
  "Plausible text of about `words` words built from the blog's paragraphs."
  [paragraphs title n words]
  (let [sentences (cycle (concat (drop (mod n (count paragraphs)) paragraphs) paragraphs))
        lede (str "This one is about " (str/lower-case (subs title 0 1)) (subs title 1) ".")]
    (loop [out [(str "<p>" lede "</p>")]
           total (count (str/split lede #"\s+"))
           [p & more] sentences]
      (if (>= total words)
        (str/join out)
        (let [left (str/split p #"\s+")
              take-n (min (count left) (- words total))]
          (recur (conj out (str "<p>" (str/join " " (take take-n left)) "</p>"))
                 (+ total take-n)
                 more))))))

(defn- slugify [s]
  (-> (str/lower-case s) (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-|-$" "")))

(defn- published
  "When a demo post appeared. A `fresh` post is kept after the last weekly
   batch whatever day the demo is run."
  [now age {:keys [fresh]}]
  (if fresh
    (- now (min (long (* age day)) (quot (- now (curate/batch-boundary now)) 2)))
    (- now (long (* age day)))))

(defn- parsed-blog [now {:keys [slug title author tags paragraphs posts]}]
  (let [site (str "https://" slug ".example.com/")]
    {:title title
     :site-url site
     :description (first paragraphs)
     :posts (vec (for [[n [age _ post-title opts]] (map-indexed vector posts)]
                   {:guid (str slug "-" n)
                    :url (str site (slugify post-title))
                    :title post-title
                    :author (:author opts author)
                    :published-at (published now age opts)
                    :tags (:tags opts [(first tags)])
                    :content-html (if (:showcase opts)
                                    showcase-html
                                    (body paragraphs post-title n
                                          (:words opts (+ 320 (* 90 (mod (* 7 n) 8))))))}))}))

(def ^:private states
  {:read {:fraction 1.0 :rating 0}
   :liked {:fraction 1.0 :rating 1}
   :disliked {:fraction 0.08 :rating -1}
   :skimmed {:fraction 0.08 :rating 0}})

(defn- apply-history! [db now feed-id {:keys [slug posts]}]
  (doseq [[n [age state]] (map-indexed vector posts)
          :when state
          :let [{:keys [fraction rating]} (states state)
                opened (min now (+ (- now (long (* age day))) (* 3 hour)))]]
    (db/exec! db ["UPDATE posts SET opened_at = ?, read_fraction = ?, rating = ?
                   WHERE feed_id = ? AND guid = ?"
                  opened fraction rating feed-id (str slug "-" n)])))

(def ^:private rules
  "One of each kind of rule, as [blog-slug-or-nil field op value]."
  [[nil "title" "contains" "Sponsored"]
   ["ledger-and-lark" "tags" "contains" "economics"]
   ["ledger-and-lark" "author" "contains" "Bob"]
   ["harbour-dispatches" "words" "at-least" "100"]
   ["tin-roof-theory" "words" "at-most" "3000"]])

(defn seed!
  "Fills an empty database with blogs, history, ratings and rules."
  [db now]
  (let [ids (into {}
                  (for [{:keys [slug level bucket error] :as blog} blogs]
                    (let [url (str "https://" slug ".example.com/feed.xml")
                          {:keys [id]} (app/store-feed! db now url (parsed-blog now blog) {})
                          oldest (apply max (map first (:posts blog)))]
                      (db/exec! db ["UPDATE feeds SET added_at = ?, level = ?, level_source = ?, bucket = ?,
                                       level_changed_at = ?, bucket_changed_at = ?, last_error = ?
                                     WHERE id = ?"
                                    (- now (long (* (+ oldest 1) day))) level
                                    (if (= "sometimes" level) "user" "auto") bucket
                                    (- now day) (- now day) error id])
                      (apply-history! db now id blog)
                      [slug id])))]
    (doseq [[slug field op value] rules]
      (app/add-rule! db {:feed-id (ids slug) :field field :op op :value value}))
    ;; signals were written directly, so make the score model start over
    (app/set-setting! db :slider (:slider (app/settings db)))))
