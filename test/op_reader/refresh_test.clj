(ns op-reader.refresh-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [op-reader.app :as app]
            [op-reader.fetch :as fetch]
            [op-reader.refresh :as refresh]
            [op-reader.temp-db :refer [*db* call-with-db]]))

(use-fixtures :each call-with-db)

(def feed-xml "<rss><channel><title>Filled in</title><item><guid>1</guid><title>p</title></item></channel></rss>")

(deftest polls-everything-and-isolates-failures
  (app/import-opml! *db* (System/currentTimeMillis)
                    "<opml><body><outline xmlUrl='https://ok.example.com/f'/><outline xmlUrl='https://bad.example.com/f'/></body></opml>")
  (let [sent (atom [])]
    (with-redefs [fetch/fetch-url
                  (fn [url caching]
                    (swap! sent conj [url caching])
                    (cond
                      (re-find #"bad" url) (throw (ex-info "bad.example.com is having trouble (500)." {}))
                      (:etag caching) {:status 304}
                      :else {:status 200 :body feed-xml :url "https://ok.example.com/moved" :etag "v1"}))]
      (refresh/refresh-all! *db*)
      (refresh/refresh-all! *db*))
    (let [[bad ok] (sort-by :url (mapcat :feeds (app/levels *db*)))]
      (is (= "bad.example.com is having trouble (500)." (:last-error bad)))
      (is (= ["Filled in" nil] ((juxt :title :last-error) ok)))
      (is (= 1 (count (:visible (app/feed-page *db* (System/currentTimeMillis) (:id ok)))))))
    (is (some #(= "v1" (:etag (second %))) @sent) "the second poll is conditional")
    (with-redefs [fetch/find-feed (fn [_] (throw (AssertionError. "should not look it up")))]
      (is (false? (:new? (app/subscribe! *db* (System/currentTimeMillis) "https://ok.example.com/moved")))
          "a redirect target is the same feed"))))

(deftest stops
  (with-redefs [refresh/refresh-all! (fn [_])]
    (is (nil? ((refresh/start! *db*))))))

(defn- import! [& urls]
  (app/import-opml! *db* (System/currentTimeMillis)
                    (str "<opml><body>"
                         (apply str (for [u urls] (str "<outline xmlUrl='" u "'/>")))
                         "</body></opml>")))

(deftest a-fetch-that-never-returns-does-not-stop-the-rounds
  (import! "https://hung.example.com/f")
  (let [release (atom false)]
    (try
      (with-redefs [fetch/timeout-ms 50
                    fetch/fetch-url (fn [_ _]
                                      ;; deaf to interrupts, like a stuck read
                                      (while (not @release)
                                        (try (Thread/sleep 10)
                                             (catch InterruptedException _))))]
        (is (not= :hung (deref (future (refresh/refresh-all! *db*)) 5000 :hung))))
      (finally (reset! release true)))))

(deftest new-imports-are-fetched-by-themselves
  (import! "https://old.example.com/f")
  (let [sent (atom [])]
    (with-redefs [fetch/fetch-url (fn [url _]
                                    (swap! sent conj url)
                                    {:status 200 :body feed-xml :url url})]
      (refresh/refresh-new! *db*)
      (import! "https://new.example.com/f")
      (refresh/refresh-new! *db*))
    (is (= ["https://old.example.com/f" "https://new.example.com/f"] @sent))
    (is (= 2 (count (app/menu *db* (System/currentTimeMillis)))))))
