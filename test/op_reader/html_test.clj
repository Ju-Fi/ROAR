(ns op-reader.html-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [op-reader.html :as html])
  (:import (org.jsoup Jsoup)))

(def post-url "https://blog.example.com/2026/post")

(defn- clean [s] (html/sanitize s post-url))
(defn- render [s] (html/render (clean s) post-url))
(defn- select [s css] (.select (Jsoup/parseBodyFragment s) ^String css))
(defn- attr [s css a] (.attr (select s css) ^String a))

(deftest removes-anything-active
  (let [out (clean (str "<script>alert(1)</script><style>p{}</style><p onclick='x()' style='color:red'>hi</p>"
                        "<a href='javascript:alert(1)'>a</a><a href=' JaVa\tScRiPt:alert(1)'>b</a>"
                        "<a href='data:text/html,<script>'>c</a><img src='data:image/svg+xml,<svg>' onerror=x>"
                        "<a href='vbscript:x'>d</a><form action=/x><input></form><object data=x></object>"
                        "<math><annotation-xml encoding='text/html'><script>1</script></annotation-xml></math>"
                        "<video src='javascript:1' poster='file:///etc/passwd'></video>"
                        "<img srcset='javascript:alert(1) 1x'><meta http-equiv=refresh><base href=//evil>"))]
    (is (not (re-find #"(?i)script|onclick|onerror|style|data:|<form|<input|<object|<meta|<base|file:" out)) out)
    (is (str/includes? out "hi"))))

(deftest keeps-rich-markup
  (let [out (clean (str "<details open><summary>s</summary><p>d</p></details>"
                        "<picture><source srcset='a.webp 1x' type='image/webp'><img src='a.png' alt='A'></picture>"
                        "<table><tr><td colspan=2 rowspan=3>x</td></tr></table>"
                        "<audio controls src='/a.mp3'></audio><video controls src='v.mp4'></video>"
                        "<math display=block><mfrac><mi>a</mi><mn>2</mn></mfrac></math>"
                        "<blockquote><blockquote><ul><li><ol><li>deep</li></ol></li></ul></blockquote></blockquote>"
                        "<img src='data:image/png;base64,AAAA'><pre><code class='language-clj junk'>(x)\n  y</code></pre>"))]
    (doseq [part ["<details open" "<summary>" "srcset=\"https://blog.example.com/2026/a.webp 1x\""
                  "colspan=\"2\"" "rowspan=\"3\"" "<audio controls" "src=\"https://blog.example.com/a.mp3\""
                  "<video controls" "<mfrac>" "display=\"block\"" "data:image/png;base64,AAAA"
                  "class=\"language-clj\"" "(x)\n  y"]]
      (is (str/includes? out part) part))
    (is (= 1 (count (select out "blockquote blockquote li li"))))))

(deftest resolves-urls
  (let [out (clean "<a href='../x?q=a b'>x</a><img srcset='/i.png 1x, //cdn.example.net/w_1,h_2/j.png 2x'><a href='#top'>t</a>")]
    (is (= "https://blog.example.com/x?q=a%20b" (attr out "a:contains(x)" "href")))
    (is (= "https://blog.example.com/i.png 1x, https://cdn.example.net/w_1,h_2/j.png 2x"
           (attr out "img" "srcset")))
    (is (= "#top" (attr out "a:contains(t)" "href"))))
  (testing "without a base, relative URLs are dropped rather than pointed at us"
    (is (= "<a>x</a>" (html/sanitize "<a href='/settings'>x</a>" nil)))))

(deftest iframes-become-links
  (let [out (render "<iframe src='https://video.example.org/embed/1'></iframe>")]
    (is (= "https://video.example.org/embed/1" (attr out "a" "href")))
    (is (= "_blank" (attr out "a" "target")))
    (is (empty? (select out "iframe")))))

(deftest footnotes
  (testing "a reference inside sup, with its backlink left alone"
    (let [out (render (str "<p>Text<sup><a href='#fn1' id='ref1'>1</a></sup></p>"
                           "<ol><li id='fn1'>Note <a href='#ref1'>↩</a></li></ol>"))]
      (is (= "a-fn1" (attr out "a.fn-ref" "data-fn")))
      (is (= "#a-fn1" (attr out "a.fn-ref" "href")))
      (is (= 1 (count (select out ".fn-ref"))))
      (is (= "#a-ref1" (attr out "li a" "href")))
      (is (= 1 (count (select out "li#a-fn1"))))))
  (testing "full post URL plus hash, marker text outside sup"
    (let [out (render (str "<p><a href='" post-url "#n'>[2]</a></p><p id='n'>two</p>"))]
      (is (= "a-n" (attr out "a.fn-ref" "data-fn")))))
  (testing "a numbered backlink is not a reference"
    (let [out (render (str "<p><a id='footnote-anchor-1' href='#footnote-1'>1</a></p>"
                           "<div><a id='footnote-1' href='#footnote-anchor-1'>1</a><p>body</p></div>"))]
      (is (= 1 (count (select out ".fn-ref"))))
      (is (str/includes? (.text (select out "#a-footnote-1")) "body")
          "the id moves to the block so the popover has content")))
  (testing "empty named anchor before its paragraph"
    (let [out (render "<p>x<sup><a href='#f'>*</a></sup></p><a name='f'></a><p>starred</p>")]
      (is (= "starred" (.text (select out "p#a-f"))))))
  (testing "section links are just links"
    (let [out (render "<a href='#intro'>Back to the introduction</a><h2 id='intro'>Intro</h2>")]
      (is (empty? (select out ".fn-ref")))
      (is (= "#a-intro" (attr out "a" "href")))))
  (testing "plain-text markers"
    (let [out (render "<p>Claim.[1] Other.[2]</p><h3>Notes</h3><p>[1] Because.</p><p>2. Also.</p>")]
      (is (= 2 (count (select out "a.fn-ref"))))
      (is (= "[1] Because." (.text (select out (str "#" (attr out "a.fn-ref:contains([1])" "data-fn"))))))
      (is (= "2. Also." (.text (select out (str "#" (attr out "a.fn-ref:contains([2])" "data-fn"))))))))
  (testing "brackets without a note stay text"
    (is (empty? (select (render "<p>x[1] = y</p><p>more</p>") "a")))))

(deftest reader-dressing
  (let [out (render "<table><tr><td>1</td></tr></table><img src='/a.png'><a href='https://else.example.org'>o</a>")]
    (is (= 1 (count (select out "div.table-wrap > table"))))
    (is (= "lazy" (attr out "img" "loading")))
    (is (= "no-referrer" (attr out "img" "referrerpolicy")))
    (is (= "noopener noreferrer" (attr out "a" "rel"))))
  (testing "feeds cannot borrow the app's classes or ids"
    (let [out (render "<div id='search' class='fn-ref table-wrap toolbar'>x</div>")]
      (is (= "a-search" (attr out "div" "id")))
      (is (= "" (attr out "div" "class"))))))

(deftest plain-text-and-counting
  (is (= "One two three four" (html/text "<p>One</p><p>two<br>three</p><script>no</script><b>fo</b>ur")))
  (is (= 4 (html/word-count "<ul><li>One,</li><li>two — 3</li></ul><p>four</p>")))
  (is (zero? (html/word-count nil))))

(deftest addresses-browsers-accept-are-kept
  (doseq [[url kept] {"https://en.wikipedia.org/wiki/A_[b]" "https://en.wikipedia.org/wiki/A_%5Bb%5D"
                      "https://x.com/100%" "https://x.com/100%25"
                      "https://x.com/?q=100%&b" "https://x.com/?q=100%25&b"
                      "https://x.com/400%_FPL" "https://x.com/400%25_FPL"
                      "https://x.com/a#b#c" "https://x.com/a#b%23c"
                      "\u200bhttps://x.com/z" "https://x.com/z"
                      "https://x.com/%41?a[]=1" "https://x.com/%41?a[]=1"
                      "http://[::1]:8/p" "http://[::1]:8/p"
                      "p[1].html" "https://blog.example.com/2026/p%5B1%5D.html"}]
    (let [out (clean (str "<a href='" url "'>l</a><img src='" url "'>"))]
      (is (= [kept kept] [(attr out "a" "href") (attr out "img" "src")]) url)))
  (is (= "ftp://ftp.example.org/f" (attr (clean "<a href='ftp://ftp.example.org/f'>f</a>") "a" "href"))))

(deftest one-block-holding-text-and-notes
  (let [out (render (str "<div>Long text [<a href='#f1n'><font>1</font></a>] more [<a href='#f2n'>2</a>]"
                         "<br><br><b>Notes</b><br><br>[<a name='f1n'><font>1</font></a>] The note."
                         "<br><br>[<a name=f2n>2</a>] Two</div>"))]
    (is (= "[1] The note." (.text (select out "span#a-f1n[data-fn-note]"))))
    (is (= "[2] Two" (.text (select out "span#a-f2n[data-fn-note]"))))
    (is (= ["a-f1n" "a-f2n"] (map #(.attr % "data-fn") (select out "a.fn-ref"))))
    (is (empty? (select out "div#a-f1n"))))
  (testing "notes separated by single line breaks, with no block around them"
    (let [out (render (str "Text<sup><a href='#n1'>1</a></sup><sup><a href='#n2'>2</a></sup><br><br>"
                           "<a name=n1>1</a> First.<br><a name=n2>2</a> Second."))]
      (is (= "1 First." (.text (select out "#a-n1"))))
      (is (= "2 Second." (.text (select out "#a-n2"))))))
  (testing "notes run together on one line"
    (let [out (render (str "<p>Text [<a href='#n1'>1</a>] [<a href='#n2'>2</a>]<br><br>"
                           "[<a name=n1>1</a>] First. [<a name=n2>2</a>] Second.</p>"))]
      (is (= "[1] First." (.text (select out "#a-n1"))))
      (is (= "[2] Second." (.text (select out "#a-n2")))))))

(deftest ways-back-are-marked
  (doseq [[shape html]
          {"hugo" (str "<p>x<sup id='fnref:1'><a href='#fn:1'>1</a></sup></p>"
                       "<ol><li id='fn:1'>Note <a class='footnote-return' href='#fnref:1'><sup>[return]</sup></a></li></ol>")
           "substack" (str "<p>x<a id='footnote-anchor-1' href='#footnote-1' class='footnote-anchor'>1</a></p>"
                           "<div class='footnote'><a id='footnote-1' href='#footnote-anchor-1' class='footnote-number'>1</a>"
                           "<p>Note.</p></div>")
           "word" (str "<p>x <a href='#_ftn1' name='_ftnref1'>[1]</a></p>"
                       "<p><a href='#_ftnref1' name='_ftn1'>[1]</a> Word note.</p>")
           "repeated" (str "<p>x<sup id='r1'><a href='#background'>1</a></sup> y<sup id='r2'><a href='#background'>1</a></sup></p>"
                           "<ol><li id='background'>Note <a href='#r2'>↩2</a></li></ol>")
           "unfamiliar names" (str "<p>x<a name=r1 href='#a1'>[1]</a></p>"
                                   "<p><a name=a1 href='#r1'>[1]</a> note</p>")}]
    (let [out (render html)
          refs (select out "a.fn-ref")
          note (select out (str "[id=\"" (.attr (.first refs) "data-fn") "\"]"))]
      (is (= (if (= "repeated" shape) 2 1) (count refs)) shape)
      (is (= 1 (count (.select note "a[data-fn-back]"))) shape))))

(deftest full-address-footnotes-survive-small-differences
  (let [tracked "https://www.example.org/p/?utm_source=rss&utm_medium=x"
        out (html/render (str "<p><sup><a href='http://example.org/p#fn1'>1</a></sup>"
                              "<a href='http://example.org/p#elsewhere'>2</a>"
                              "<a href='http://example.org/q#fn1'>3</a></p><ol><li id='fn1'>Note</li></ol>")
                         tracked)]
    (is (= ["a-fn1"] (map #(.attr % "data-fn") (select out "a.fn-ref"))))
    (is (= 2 (count (select out "a[target=_blank]"))))))

(deftest plain-notes-sharing-a-paragraph
  (let [out (render "<p>x [1] y [2]</p><h2>Notes</h2><p>[1] one<br>[2] two</p>")
        note #(.text (select out (str "#" (attr out (str "a.fn-ref:contains([" % "])") "data-fn"))))]
    (is (= "[1] one" (note 1)))
    (is (= "[2] two" (note 2)))))

(deftest hostile-nesting-is-flattened
  (let [deep (str (str/join (repeat 5000 "<b><blockquote>")) "x [1]<p>[1] n</p>")
        out (clean deep)]
    (is (< (apply max (map #(count (.parents %)) (select out "*"))) 110))
    (is (str/includes? (html/render out post-url) "x "))
    (is (string? (html/render deep post-url)) "rendering alone copes too")))
