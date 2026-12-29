(ns op-reader.web-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [op-reader.app :as app]
            [op-reader.db :as db]
            [op-reader.demo :as demo]
            [op-reader.temp-db :refer [settle-models!]]
            [op-reader.time :as time]
            [op-reader.web :as web])
  (:import (java.io ByteArrayInputStream File)
           (java.net URLEncoder)))

(def ^:dynamic *db* nil)
(def ^:dynamic *handler* nil)

(defn- with-demo-db [f]
  (let [file (File/createTempFile "op-reader-web" ".db")
        db (db/open (.getPath file))]
    (try
      (demo/seed! db (System/currentTimeMillis))
      (binding [*db* db
                *handler* (web/handler db {:allowed-hosts #{"reader.tailnet.example"}})]
        (f))
      (finally
        (settle-models!)
        (doseq [suffix ["" "-wal" "-shm"]]
          (io/delete-file (str (.getPath file) suffix) true))))))

(use-fixtures :each with-demo-db)

(defn- request
  "A ring request as http-kit would build it."
  [method uri & {:keys [query body headers]}]
  (*handler* {:request-method method
              :uri uri
              :query-string query
              :scheme :http
              :headers (merge {"host" "localhost:7777"} headers)
              :body (when body (ByteArrayInputStream. (.getBytes ^String body "UTF-8")))}))

(defn- GET [uri & opts]
  (apply request :get uri opts))

(defn- POST
  "A same-origin JSON POST. `data` may be a raw string."
  [uri data & {:keys [headers]}]
  (request :post uri
           :body (if (or (nil? data) (string? data)) data (json/write-str data))
           :headers (merge {"origin" "http://localhost:7777"} headers)))

(defn- text [response]
  (let [b (:body response)]
    (if (string? b) b (slurp b))))

(defn- data [response]
  (json/read-str (text response) :key-fn keyword))

(defn- encode [s] (URLEncoder/encode (str s) "UTF-8"))

(defn- feeds []
  (mapcat :feeds (app/levels *db*)))

(defn- first-post []
  (-> (app/menu *db* (System/currentTimeMillis)) first :posts first))

(defn- page-uris []
  (concat ["/" "/shelves" "/picks" "/levels" "/add" "/settings" "/search"]
          (for [f (feeds)] (str "/feed/" (:id f)))
          [(str "/post/" (:id (first-post)))]))

(deftest every-page-renders
  (doseq [uri (page-uris)]
    (testing uri
      (let [r (GET uri)
            body (text r)]
        (is (= 200 (:status r)))
        (is (str/starts-with? body "<!DOCTYPE html>"))
        (is (str/includes? body "name=\"viewport\""))
        (is (not (re-find #"(?i)<script(?![^>]*\ssrc=)|\son[a-z]+=\"" body))
            "CSP forbids inline scripts and handlers")))))

(deftest nothing-counts-what-is-unread
  (doseq [uri (page-uris)]
    (let [body (text (GET uri))]
      (is (not (re-find #"(?i)unread|\b\d+\s+new\b|\bnew\s+(posts|items)\b" body)) uri))))

(deftest the-reader-loads-katex-and-marks-the-post-opened
  (let [post (->> (feeds)
                  (mapcat #(:visible (app/feed-page *db* (System/currentTimeMillis) (:id %))))
                  (remove :opened-at)
                  first)
        body (text (GET (str "/post/" (:id post))))]
    (is (str/includes? body "katex.min.js"))
    (is (str/includes? body (str "data-reader=\"" (:id post) "\"")))
    (is (:opened-at (app/post *db* (System/currentTimeMillis) (:id post))))
    (is (not (str/includes? (text (GET "/")) "katex")))))

(deftest static-files-manifest-and-export
  (doseq [[uri type] [["/static/app.css" "text/css"]
                      ["/static/app.js" "text/javascript"]
                      ["/static/icons/icon.svg" "image/svg+xml"]
                      ["/static/vendor/katex/katex.min.js" "text/javascript"]]]
    (let [r (GET uri :query "v=1")]
      (is (= 200 (:status r)) uri)
      (is (str/starts-with? (get-in r [:headers "Content-Type"]) type))
      (is (str/includes? (get-in r [:headers "Cache-Control"]) "immutable"))))
  (is (re-find #"/static/app\.js\?v=\d+" (text (GET "/"))))
  (let [m (data (GET "/manifest.webmanifest"))]
    (is (= (str "/share/" (app/share-token *db*)) (get-in m [:share_target :action])))
    (is (= "GET" (get-in m [:share_target :method])))
    (is (= {:title "title" :text "text" :url "url"} (get-in m [:share_target :params]))))
  (let [r (GET "/export.opml")]
    (is (= 200 (:status r)))
    (is (str/includes? (text r) "<opml"))))

(deftest static-files-cannot-escape
  (doseq [uri ["/static/../deps.edn" "/static/%2e%2e/deps.edn" "/static/..%2fdeps.edn"
               "/static/vendor/../../directory.edn" "/static//etc/passwd" "/static/"
               "/static/vendor" "/static/vendor/katex/LICENSE" "/static/missing.css"
               "/static/..\\deps.edn"]]
    (is (= 404 (:status (GET uri))) uri)))

(deftest missing-things-are-404
  (doseq [uri ["/nope" "/feed/999999" "/feed/abc" "/post/999999" "/post/abc" "/api/nope" "/a/b/c"]]
    (is (= 404 (:status (GET uri))) uri))
  (is (= 404 (:status (POST "/api/nope" {}))))
  (is (= 404 (:status (POST "/api/feed/1/explode" {}))))
  (is (= 404 (:status (POST "/api/feed/abc/unsubscribe" {}))))
  (is (= 404 (:status (POST "/shelves" {}))))
  (is (= 405 (:status (request :put "/")))))

(deftest every-response-carries-security-headers
  (doseq [r [(GET "/") (GET "/nope") (GET "/static/app.js") (POST "/api/rules" "{")
             (GET "/" :headers {"host" "evil.example"})]]
    (is (str/includes? (get-in r [:headers "Content-Security-Policy"])
                       "default-src 'none'; script-src 'self';"))
    (is (= "nosniff" (get-in r [:headers "X-Content-Type-Options"])))
    (is (= "no-referrer" (get-in r [:headers "Referrer-Policy"])))))

(deftest only-known-hosts-are-served
  (doseq [host ["localhost" "localhost:7777" "127.0.0.1:80" "[::1]:7777"
                "reader.tailnet.example" "Reader.Tailnet.Example:443"]]
    (is (= 200 (:status (GET "/" :headers {"host" host}))) host))
  (doseq [host ["evil.example" "localhost.evil.example" "127.0.0.1.nip.io" "" "localhost'\"<x>" nil]]
    (is (= 403 (:status (GET "/" :headers {"host" host}))) (pr-str host))))

(deftest posts-need-the-same-origin
  (let [id (:id (first (feeds)))
        attempt (fn [headers]
                  (:status (request :post (str "/api/feed/" id "/rename")
                                    :body "{\"title\":\"Renamed\"}" :headers headers)))]
    (is (= 403 (attempt {})))
    (is (= 403 (attempt {"origin" "https://evil.example"})))
    (is (= 403 (attempt {"origin" "null"})))
    (is (= 403 (attempt {"origin" "http://localhost:9999"})))
    (is (= 403 (attempt {"sec-fetch-site" "cross-site"})))
    (is (not= "Renamed" (:title (first (filter #(= id (:id %)) (feeds))))))
    (is (= 200 (attempt {"sec-fetch-site" "same-origin"})))
    (is (= 200 (attempt {"origin" "http://localhost:7777"})))
    (is (= "Renamed" (:title (first (filter #(= id (:id %)) (feeds))))))))

(deftest malformed-input-is-refused
  (let [post-id (:id (first-post))
        progress (str "/api/post/" post-id "/progress")]
    (doseq [body ["{" "[1]" "nonsense" "\"x\"" (apply str (repeat 30000 "["))]]
      (is (= 400 (:status (POST "/api/rules" body))) (subs body 0 (min 10 (count body)))))
    (is (= 413 (:status (POST "/api/rules" (str "{\"a\":\"" (apply str (repeat 70000 "x")) "\"}")))))
    (is (= 400 (:status (POST progress {:fraction 2 :position "0:0"}))))
    (is (= 400 (:status (POST progress {:fraction 0.5 :position "<x>"}))))
    (is (= 400 (:status (POST progress {}))))
    (is (= 400 (:status (POST (str "/api/post/" post-id "/rate") {:rating 5}))))
    (is (= 400 (:status (POST "/api/settings" {:slider "lots"}))))
    (is (= 400 (:status (POST "/api/subscribe" {:input "  "}))))
    (is (= 400 (:status (POST "/api/subscribe" {}))))
    (is (= 400 (:status (POST (str "/api/feed/" (:id (first (feeds))) "/level") {:level "loud"}))))
    (is (= 200 (:status (GET "/search" :query "q=%zz"))))
    (is (= 200 (:status (GET "/api/search" :query "q=%22*-"))))))

(deftest human-errors-become-json
  (let [r (POST "/api/rules" {:feed-id nil :field "title" :op "at-least" :value "x"})]
    (is (= 400 (:status r)))
    (is (seq (:error (data r)))))
  (with-redefs [app/subscribe! (fn [& _] (throw (ex-info "No feed found there." {})))]
    (let [r (POST "/api/subscribe" {:input "example.com"})]
      (is (= 422 (:status r)))
      (is (= "No feed found there." (:error (data r))))))
  (with-redefs [app/subscribe! (fn [& _] (throw (RuntimeException. "secret detail")))]
    (binding [*err* (java.io.StringWriter.)]
      (let [r (POST "/api/subscribe" {:input "example.com"})]
        (is (= 500 (:status r)))
        (is (not (str/includes? (text r) "secret detail")))))))

(deftest reading-and-rating
  (let [id (:id (first-post))]
    (is (= 200 (:status (POST (str "/api/post/" id "/progress") {:fraction 0.4 :position "3:250"}))))
    (is (= "3:250" (:position (app/post *db* (System/currentTimeMillis) id))))
    (is (str/includes? (text (GET (str "/post/" id))) "start from the top"))
    (is (= 200 (:status (POST (str "/api/post/" id "/rate") {:rating -1}))))
    (is (= -1 (:rating (app/post *db* (System/currentTimeMillis) id))))
    (is (= 200 (:status (POST (str "/api/post/" id "/rate") {:rating 0}))))
    (is (= 0 (:rating (app/post *db* (System/currentTimeMillis) id))))))

(deftest rules-can-be-added-edited-and-deleted
  (let [feed-id (:id (first (feeds)))
        r (POST "/api/rules" {:feed-id feed-id :field "words" :op "at-least" :value 1000000})
        rule-id (get-in (data r) [:rule :id])
        page #(text (GET (str "/feed/" feed-id)))]
    (is (= 200 (:status r)))
    (is (str/includes? (page) "only show posts with at least 1000000 words"))
    (is (str/includes? (page) "&lt; 1000000"))
    (is (= 200 (:status (POST (str "/api/rules/" rule-id) {:op "at-least" :value 2000000}))))
    (is (str/includes? (page) "&lt; 2000000"))
    (is (= 200 (:status (POST (str "/api/rules/" rule-id "/delete") nil))))
    (is (not (str/includes? (page) "2000000")))
    (is (= 200 (:status (POST "/api/suggestions/dismiss"
                              {:feed-id feed-id :field "title" :op "contains" :value "Open Thread"}))))))

(deftest managing-a-feed
  (let [id (:id (first (feeds)))
        url (fn [action] (str "/api/feed/" id "/" action))
        listed? #(boolean (some (comp #{id} :id) (feeds)))]
    (is (= 200 (:status (POST (url "level") {:level "sometimes"}))))
    (is (= 200 (:status (POST (url "level") {:level "auto"}))))
    (is (= 200 (:status (POST (url "unsubscribe") nil))))
    (is (not (listed?)))
    (is (= 200 (:status (POST (url "resubscribe") nil))))
    (is (listed?))))

(deftest settings-and-import
  (let [r (POST "/api/settings" {:posts-per-feed 5})]
    (is (= 200 (:status r)))
    (is (= 5 (:posts-per-feed (data r)) (:posts-per-feed (app/settings *db*)))))
  (let [r (POST "/api/import"
                "<opml><body><outline type=\"rss\" text=\"X\" xmlUrl=\"https://imported.example/feed\"/></body></opml>")]
    (is (= 200 (:status r)))
    (is (= 1 (:added (data r))))))

(deftest search-answers-the-typeahead
  (let [feed (first (feeds))
        word (first (str/split (:title feed) #"\s+"))
        r (data (GET "/api/search" :query (str "q=" (encode word))))]
    (is (some #{(:id feed)} (map :id (:feeds r))))
    (is (str/includes? (text (GET "/search" :query (str "q=" (encode word))))
                       (str "href=\"/feed/" (:id feed) "\""))))
  (is (str/includes? (text (GET "/search" :query "q=example.org"))
                     "Subscribe to example.org")))

(deftest the-add-page-leads-with-the-bookmarklet
  (let [token (app/share-token *db*)
        body (text (GET "/add"))]
    (is (str/includes? body (str "href=\"javascript:location.href=&apos;http://localhost:7777/share/" token)))
    (is (< (str/index-of body "From your browser") (str/index-of body "Search or paste")
           (str/index-of body "OPML")))
    (is (str/includes? (text (GET "/add" :headers {"x-forwarded-proto" "https"
                                                   "host" "reader.tailnet.example"}))
                       (str "https://reader.tailnet.example/share/" token)))))

(deftest sharing-with-the-right-token-subscribes
  (let [token (app/share-token *db*)
        id (:id (first (feeds)))
        seen (atom [])]
    (with-redefs [app/subscribe! (fn [_ _ input]
                                   (swap! seen conj input)
                                   {:feed {:id id} :new? true})]
      (doseq [query [(str "url=" (encode "https://blog.example/a?b=1&c=2"))
                     (str "title=Hi&text=" (encode "Read this https://blog.example/post"))
                     "text=blog.example"]]
        (let [r (GET (str "/share/" token) :query query)]
          (is (= 303 (:status r)) query)
          (is (= (str "/feed/" id "?added=1") (get-in r [:headers "Location"]))))))
    (is (= ["https://blog.example/a?b=1&c=2" "https://blog.example/post" "blog.example"] @seen))
    (is (str/includes? (text (GET (str "/feed/" id) :query "added=1")) "Undo"))
    (is (= 400 (:status (GET (str "/share/" token) :query "text=just+words"))))
    (with-redefs [app/subscribe! (fn [& _] (throw (ex-info "No feed found there." {})))]
      (let [r (GET (str "/share/" token) :query "url=blog.example")]
        (is (= 422 (:status r)))
        (is (str/includes? (text r) "No feed found there."))))))

(deftest sharing-with-a-wrong-token-only-asks
  (with-redefs [app/subscribe! (fn [& _] (throw (AssertionError. "must not subscribe")))]
    (let [r (GET "/share/wrong" :query "url=https%3A%2F%2Fblog.example%2F")
          body (text r)]
      (is (= 403 (:status r)))
      (is (str/includes? body "data-subscribe=\"https://blog.example/\""))
      (is (not (str/includes? body (app/share-token *db*)))))))

(deftest hostile-feed-content-is-inert
  (let [now (System/currentTimeMillis)
        feed (app/store-feed!
              *db* now "https://evil.example/feed"
              {:title "<script>alert(1)</script>"
               :site-url "javascript:alert(2)"
               :description "\"><img src=x onerror=alert(3)>"
               :posts [{:guid "1" :url "javascript:alert(4)" :title "<img src=x onerror=alert(5)>"
                        :author "<b onclick=x>" :published-at (- now 1000)
                        :content-html "<p>fine</p><script>alert(6)</script><a href=\"javascript:alert(7)\">x</a>"
                        :tags ["\"><script>alert(8)</script>"]}]}
              {})
        post (first (:visible (app/feed-page *db* now (:id feed))))]
    (doseq [uri ["/" "/shelves" "/levels" (str "/feed/" (:id feed)) (str "/post/" (:id post))]]
      (let [body (text (GET uri))]
        (is (not (str/includes? body "<script>alert")) uri)
        (is (not (str/includes? body "<img src=x")) uri)
        (is (not (str/includes? body "<b onclick")) uri)
        (is (not (str/includes? body "href=\"javascript:")) uri)))))

(defn- unopened-post []
  (->> (feeds)
       (mapcat #(:visible (app/feed-page *db* (System/currentTimeMillis) (:id %))))
       (remove :opened-at)
       first))

(deftest only-a-real-visit-marks-a-post-opened
  (let [id (:id (unopened-post))
        opened? #(some? (:opened-at (app/post *db* (System/currentTimeMillis) id)))
        visit (fn [headers] (:status (GET (str "/post/" id) :headers headers)))]
    (doseq [headers [{"sec-fetch-dest" "image" "sec-fetch-site" "cross-site"}
                     {"sec-fetch-dest" "image" "sec-fetch-site" "same-origin"}
                     {"sec-fetch-dest" "document" "sec-fetch-site" "cross-site"}
                     {"sec-fetch-dest" "empty"}
                     {"sec-purpose" "prefetch;prerender"}
                     {"purpose" "prefetch"}
                     {"accept" "image/avif,image/webp,*/*;q=0.8"}]]
      (is (= 200 (visit headers)))
      (is (not (opened?)) (pr-str headers)))
    (visit {"sec-fetch-dest" "document" "sec-fetch-site" "same-origin" "accept" "text/html,*/*"})
    (is (opened?))
    (testing "a browser that says nothing is believed"
      (let [other (:id (unopened-post))]
        (GET (str "/post/" other))
        (is (:opened-at (app/post *db* (System/currentTimeMillis) other)))))))

(deftest importing-announces-new-blogs
  (let [calls (atom 0)
        handler (web/handler *db* {:on-import #(swap! calls inc)})
        import! #(binding [*handler* handler]
                   (:status (POST "/api/import" "<opml><body><outline xmlUrl='https://n.example/f'/></body></opml>")))]
    (is (= 200 (import!)))
    (is (= 1 @calls))
    (is (= 200 (import!)))
    (is (= 1 @calls) "nothing added, nothing to fetch")))

(deftest an-auto-level-can-be-confirmed
  (let [id (:id (first (feeds)))
        page #(text (GET (str "/feed/" id)))]
    (POST (str "/api/feed/" id "/level") {:level "auto"})
    (is (re-find #"<option selected value=\"auto\">op-reader decides \(now: " (page)))
    (is (not (re-find #"<option selected value=\"always\"" (page))))
    (POST (str "/api/feed/" id "/level") {:level "always"})
    (is (re-find #"<option selected value=\"always\"" (page)))
    (is (not (str/includes? (page) "op-reader decides")))))

(deftest hovering-shows-the-exact-date-and-length
  (let [{:keys [id published-at]} (some #(first (:posts %)) (app/menu *db* (System/currentTimeMillis)))
        body (text (GET (str "/post/" id)))]
    (is (str/includes? body (str "title=\"" (time/full published-at) "\"")))
    (is (re-find #"<span title=\"[\d,]+ words?\">\d+ min read</span>" body))))

(deftest shared-text-loses-its-punctuation
  (let [token (app/share-token *db*)
        seen (atom [])]
    (with-redefs [app/subscribe! (fn [_ _ input]
                                   (swap! seen conj input)
                                   {:feed {:id 1} :new? true})]
      (doseq [query [(str "text=" (encode "Look at this (https://a.com/x)."))
                     (str "text=" (encode "see https://en.wikipedia.org/wiki/A_(b), ok"))
                     (str "text=" (encode "[https://a.com/y]!"))
                     (str "url=" (encode "https://a.com/it's?q=(z)!"))]]
        (GET (str "/share/" token) :query query)))
    (is (= ["https://a.com/x" "https://en.wikipedia.org/wiki/A_(b)" "https://a.com/y"
            "https://a.com/it's?q=(z)!"]
           @seen))))

(deftest a-stack-overflow-still-gets-the-error-page
  (with-redefs [app/menu (fn [& _] (throw (StackOverflowError.)))]
    (binding [*err* (java.io.StringWriter.)]
      (let [r (GET "/")]
        (is (= 500 (:status r)))
        (is (get-in r [:headers "Content-Security-Policy"]))))))

(deftest a-badly-typed-rule-is-refused
  (doseq [rule [{:field {} :op "contains" :value "x"} {:field "title" :op "contains" :value ["x"]}]]
    (is (= 400 (:status (POST "/api/rules" rule)))))
  (is (= 400 (:status (POST "/api/suggestions/dismiss" {:feed-id 1 :field {} :op "contains" :value "x"})))))
