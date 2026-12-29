(ns op-reader.fetch-test
  (:require [clojure.test :refer [deftest is testing]]
            [op-reader.fetch :as fetch])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util.zip GZIPOutputStream)))

(defn- response
  ([status body] (response status body {}))
  ([status ^String body headers]
   {:status status :headers headers
    :body (ByteArrayInputStream. (.getBytes (or body "") "UTF-8"))}))

(defn- gzip [^bytes data]
  (let [out (ByteArrayOutputStream.)]
    (with-open [z (GZIPOutputStream. out)] (.write z data))
    (.toByteArray out)))

(defn- message [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(deftest conditional-get
  (let [sent (atom nil)]
    (with-redefs [fetch/send-request (fn [_ headers] (reset! sent headers) (response 304 nil))]
      (is (= {:status 304 :url "https://a.example.com/f" :etag "e1" :last-modified "then"}
             (fetch/fetch-url "https://a.example.com/f" {:etag "e1" :last-modified "then"}))))
    (is (= ["op-reader/0.1" "e1" "then"]
           (map @sent ["User-Agent" "If-None-Match" "If-Modified-Since"])))))

(deftest gzip-and-charsets
  (with-redefs [fetch/send-request
                (fn [_ _] {:status 200
                           :headers {"content-encoding" "gzip" "content-type" "text/xml; charset=ISO-8859-1"}
                           :body (ByteArrayInputStream. (gzip (.getBytes "caf\u00e9" "ISO-8859-1")))})]
    (is (= "caf\u00e9" (:body (fetch/fetch-url "https://a.example.com/" {})))))
  (let [xml "<?xml version='1.0' encoding='windows-1252'?><a>\u201c</a>"]
    (is (= xml (fetch/decode (.getBytes xml "windows-1252") "application/xml"))))
  (is (= "\u00e9" (fetch/decode (.getBytes "\ufeff\u00e9" "UTF-8") nil)))
  (is (= "\u00e9" (fetch/decode (.getBytes "\u00e9" "UTF-8") "text/html; charset=nonsense"))))

(deftest plain-errors
  (doseq [[status pattern] [[404 #"404"] [403 #"refused the request"] [429 #"limiting requests"] [503 #"server error"]]]
    (with-redefs [fetch/send-request (fn [_ _] (response status "no"))]
      (is (re-find pattern (message #(fetch/fetch-url "https://a.example.com/" {}))))))
  (doseq [url ["file:///etc/passwd" "ftp://a.example.com" "not a url" "https://"]]
    (is (= "That doesn't look like a web address." (message #(fetch/fetch-url url {}))) url))
  (with-redefs [fetch/send-request (fn [_ _] (throw (java.net.ConnectException.)))]
    (is (re-find #"Couldn't reach a.example.com" (message #(fetch/fetch-url "https://a.example.com/" {}))))))

(deftest size-cap
  (with-redefs [fetch/max-bytes 100
                fetch/send-request (fn [_ _] (response 200 (apply str (repeat 101 "x"))))]
    (is (re-find #"too big" (message #(fetch/fetch-url "https://a.example.com/" {}))))))

(def feed-xml "<rss><channel><title>T</title><item><title>p</title></item></channel></rss>")

(defn- site [pages]
  (fn [url _]
    (if-let [body (pages url)]
      (response 200 body)
      (response 404 ""))))

(deftest finding-feeds
  (testing "a bare domain with an advertised feed"
    (with-redefs [fetch/send-request
                  (site {"https://a.example.com" "<html><link rel=alternate type='application/rss+xml' href='/the-feed'></html>"
                         "https://a.example.com/the-feed" feed-xml})]
      (is (= ["https://a.example.com/the-feed" "T"]
             ((juxt :url (comp :title :parsed)) (fetch/find-feed "a.example.com"))))))
  (testing "a usual path when nothing is advertised"
    (with-redefs [fetch/send-request (site {"https://a.example.com/posts/1" "<html></html>"
                                            "https://a.example.com/index.xml" feed-xml})]
      (is (= "https://a.example.com/index.xml" (:url (fetch/find-feed "https://a.example.com/posts/1"))))))
  (testing "nothing to find"
    (with-redefs [fetch/send-request (site {"https://a.example.com" "<html></html>"})]
      (is (re-find #"Couldn't find a feed" (message #(fetch/find-feed "a.example.com")))))))

(defn- stalled
  "A body that sends nothing and only gives up when closed."
  []
  (let [closed (promise)
        wait (fn [] @closed (throw (java.io.IOException. "closed")))]
    (proxy [java.io.InputStream] []
      (read ([] (wait)) ([_] (wait)) ([_ _ _] (wait)))
      (close [] (deliver closed true)))))

(deftest a-stalled-body-is-abandoned
  (doseq [headers [{} {"content-encoding" "gzip"}]]
    (with-redefs [fetch/timeout-ms 200
                  fetch/send-request (fn [_ _] {:status 200 :headers headers :body (stalled)})]
      (is (= "a.example.com took too long to answer."
             (deref (future (message #(fetch/fetch-url "https://a.example.com/" {}))) 5000 :hung))
          (pr-str headers)))))
