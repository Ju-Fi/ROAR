(ns op-reader.feed-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [op-reader.feed :as feed]
            [op-reader.time :as time]))

(def base "https://blog.example.com/feed.xml")

(deftest rss-2
  (let [parsed (feed/parse
                "<?xml version='1.0'?><rss version='2.0' xmlns:content='c' xmlns:dc='d' xmlns:atom='a'>
                 <channel><atom:link rel='self' href='/feed.xml'/><title>A &amp; B</title><link>https://blog.example.com/</link>
                 <item><title>First &amp;amp; foremost</title><link>/one</link><guid isPermaLink='false'>g1</guid>
                   <pubDate>Tue, 10 Jun 2003 04:00:00 GMT</pubDate><dc:creator><![CDATA[Ada]]></dc:creator>
                   <category>maths</category><category><![CDATA[Open Problems]]></category>
                   <description>short</description>
                   <content:encoded><![CDATA[<p>Full <b>text</b></p>]]></content:encoded></item>
                 <item><description>&lt;p&gt;No title here at all&lt;/p&gt;</description></item>
                 <item><title>Perma</title><guid>https://blog.example.com/perma</guid></item>
                 </channel></rss>" base)
        [a b c] (:posts parsed)]
    (is (= "A & B" (:title parsed)))
    (is (= "https://blog.example.com/" (:site-url parsed)))
    (is (= {:guid "g1" :url "https://blog.example.com/one" :title "First & foremost" :author "Ada"
            :published-at 1055217600000 :content-html "<p>Full <b>text</b></p>"
            :tags ["maths" "Open Problems"]}
           a))
    (is (= "No title here at all" (:title b)))
    (is (= "<p>No title here at all</p>" (:content-html b)))
    (is (nil? (:published-at b)))
    (is (= (:guid b) (:guid (second (:posts (feed/parse "<rss><channel><item/><item><description>&lt;p&gt;No title here at all&lt;/p&gt;</description></item></channel></rss>" base)))))
        "a post without guid or link gets the same guid every time")
    (is (= "https://blog.example.com/perma" (:url c)))))

(deftest rss-1
  (let [parsed (feed/parse
                "<rdf:RDF xmlns:rdf='r' xmlns='http://purl.org/rss/1.0/' xmlns:dc='d'>
                 <channel rdf:about='x'><title>Old</title><link>https://old.example.com/</link></channel>
                 <item rdf:about='https://old.example.com/1'><title>One</title><link>https://old.example.com/1</link>
                 <dc:date>2003-06-10T04:00:00Z</dc:date><dc:subject>s</dc:subject></item></rdf:RDF>" base)
        post (first (:posts parsed))]
    (is (= "Old" (:title parsed)))
    (is (= ["https://old.example.com/1" "https://old.example.com/1" 1055217600000 ["s"]]
           ((juxt :guid :url :published-at :tags) post)))))

(deftest atom-feeds
  (let [parsed (feed/parse
                "<feed xmlns='http://www.w3.org/2005/Atom' xml:base='https://atom.example.com/blog/'>
                 <title type='text'>Atomic</title><link rel='self' href='feed.atom'/><link href='./'/>
                 <author><name>Feed Author</name></author>
                 <entry><id>tag:1</id><title type='html'>&lt;em&gt;Hi&lt;/em&gt; there</title>
                   <link rel='replies' href='c'/><link rel='alternate' href='one'/>
                   <updated>2026-01-02T00:00:00Z</updated><published>2026-01-01T00:00:00Z</published>
                   <category term='t1' label='Tag One'/>
                   <content type='xhtml'><div xmlns='http://www.w3.org/1999/xhtml'><p>x <a href='rel'>y</a></p><div/></div></content></entry>
                 <entry><id>tag:2</id><title>T</title><author><name>Bo</name></author>
                   <content type='html'>&lt;p&gt;escaped&lt;/p&gt;</content></entry>
                 <entry><id>tag:3</id><title>P</title><summary type='text'>a &lt; b

second</summary></entry>
                 </feed>" base)
        [a b c] (:posts parsed)]
    (is (= "Atomic" (:title parsed)))
    (is (= "https://atom.example.com/blog/" (:site-url parsed)))
    (is (= ["Hi there" "https://atom.example.com/blog/one" "Feed Author" (time/parse-date "2026-01-01") ["Tag One"]]
           ((juxt :title :url :author :published-at :tags) a)))
    (is (str/includes? (:content-html a) "href=\"https://atom.example.com/blog/rel\""))
    (is (str/includes? (:content-html a) "<div></div>"))
    (is (= "Bo" (:author b)))
    (is (= "<p>escaped</p>" (:content-html b)))
    (is (= "<p>a &lt; b</p><p>second</p>" (:content-html c)))))

(deftest json-feed
  (let [parsed (feed/parse
                "{\"version\":\"https://jsonfeed.org/version/1.1\",\"title\":\"J\",\"home_page_url\":\"https://j.example.com\",
                  \"items\":[{\"id\":7,\"url\":\"/p\",\"content_text\":\"<hi>\",\"date_published\":\"2026-01-01T00:00:00Z\",
                  \"tags\":[\"a\"],\"authors\":[{\"name\":\"Jay\"}]}]}" base)]
    (is (= "J" (:title parsed)))
    (is (= {:guid "7" :url "https://blog.example.com/p" :title "<hi>" :author "Jay"
            :published-at (time/parse-date "2026-01-01") :content-html "<p>&lt;hi&gt;</p>" :tags ["a"]}
           (first (:posts parsed))))))

(deftest not-feeds
  (doseq [body [nil "" "<!DOCTYPE html><html><body>hi</body></html>" "{\"a\":1}" "{broken" "plain words"
                "<opml/>"]]
    (is (nil? (feed/parse body base)) (str body))))

(deftest hostile-links
  (let [post (first (:posts (feed/parse "<rss><channel><item><title>x</title><link>javascript:alert(1)</link></item></channel></rss>" base)))]
    (is (nil? (:url post)))))

(deftest discovery
  (is (= ["https://blog.example.com/atom" "https://blog.example.com/comments/feed"]
         (feed/discover "<head><link rel='alternate' type='application/rss+xml' title='Comments' href='/comments/feed'>
                         <link rel='alternate' type='application/atom+xml' href='/atom'>
                         <link rel='alternate' hreflang='fr' href='/fr'></head>"
                        "https://blog.example.com/"))))

(deftest titles-keep-literal-angle-brackets
  (is (= ["Using Vec<T> in Rust" "Vec<T> & more" "a & b c" "Generic<i32> and Map<K, V>"]
         (map :title (:posts (feed/parse
                              "<rss><channel>
                               <item><title>Using Vec&lt;T&gt; in Rust</title></item>
                               <item><title>Vec&lt;T&gt; &amp;amp; more</title></item>
                               <item><title><![CDATA[a &amp; <em>b</em> <b>c</b>]]></title></item>
                               <item><title>Generic&lt;i32&gt; and Map&lt;K, V&gt;</title></item>
                               </channel></rss>" base))))))

(deftest json-fields-of-the-wrong-type-are-ignored
  (let [parsed (feed/parse
                "{\"version\":\"https://jsonfeed.org/version/1.1\",\"title\":5,\"home_page_url\":6,
                  \"items\":[{\"id\":1,\"url\":2,\"title\":[],\"date_published\":5,\"content_html\":7,
                              \"content_text\":\"a\",\"tags\":8,\"authors\":9,\"author\":\"x\"}]}" base)]
    (is (nil? (:title parsed)))
    (is (= {:guid "1" :url nil :title "a" :author nil :published-at nil
            :content-html "<p>a</p>" :tags []}
           (first (:posts parsed)))))
  (is (= [] (:posts (feed/parse "{\"version\":\"https://jsonfeed.org/version/1\",\"items\":3}" base)))))

(deftest feeds-say-when-they-were-updated
  (is (= (time/parse-date "2026-01-02")
         (:updated-at (feed/parse "<rss><channel><lastBuildDate>2026-01-02</lastBuildDate></channel></rss>" base))
         (:updated-at (feed/parse "<feed><updated>2026-01-02</updated></feed>" base)))))
