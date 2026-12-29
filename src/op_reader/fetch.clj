(ns op-reader.fetch
  "Getting feeds over HTTP, defensively: bounded time and size, plain errors."
  (:require [clojure.string :as str]
            [op-reader.feed :as feed])
  (:import (java.io ByteArrayOutputStream InputStream)
           (java.net URI)
           (java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse
                          HttpResponse$BodyHandlers HttpTimeoutException)
           (java.nio.charset Charset)
           (java.time Duration)
           (java.util.zip GZIPInputStream)))

(def timeout-ms 20000)
(def max-bytes (* 10 1024 1024))

(def ^:private client
  (delay (-> (HttpClient/newBuilder)
             (.followRedirects HttpClient$Redirect/NORMAL)
             (.connectTimeout (Duration/ofMillis timeout-ms))
             (.build))))

(defn- fail [message data]
  (throw (ex-info message (assoc data :type :fetch))))

(defn send-request
  "One GET, returning {:status :headers :url :body}; the body is an unread
   stream and header names are lower-case. Tests replace this."
  [url headers]
  (let [builder (-> (HttpRequest/newBuilder (URI. url))
                    (.timeout (Duration/ofMillis timeout-ms)))
        _ (doseq [[k v] headers]
            (.header builder k v))
        ^HttpResponse response (.send ^HttpClient @client (.build builder)
                                      (HttpResponse$BodyHandlers/ofInputStream))]
    {:status (.statusCode response)
     :headers (into {} (for [[k vs] (.map (.headers response))] [(str/lower-case k) (first vs)]))
     :url (str (.uri response))
     :body (.body response)}))

(defn- read-capped
  "The whole stream as bytes, giving up past the size cap or the deadline. A
   watchdog closes a stalled stream so that reading cannot hang. It is armed
   before unzipping, because a gzip stream reads its header as it is made."
  ^bytes [^InputStream raw gzip? deadline host]
  (let [out (ByteArrayOutputStream.)
        buffer (byte-array 16384)
        too-slow #(fail (str host " took too long to answer.") {})
        watchdog (future
                   (Thread/sleep (long (max 1 (- (long deadline) (System/currentTimeMillis)))))
                   (.close raw))]
    (try
      (let [^InputStream in (if gzip? (GZIPInputStream. raw) raw)]
        (loop []
          (let [n (.read in buffer)]
            (when (> (System/currentTimeMillis) deadline)
              (too-slow))
            (when-not (neg? n)
              (.write out buffer 0 n)
              (when (> (.size out) max-bytes)
                (fail "That page is too big (over 10 MB)." {}))
              (recur)))))
      (.toByteArray out)
      (catch java.io.IOException e
        (if (>= (System/currentTimeMillis) deadline)
          (too-slow)
          (throw e)))
      (finally (future-cancel watchdog)))))

(defn- charset-named [s]
  (when s
    (try (Charset/forName s)
         (catch IllegalArgumentException _ nil))))

(defn decode
  "Bytes to text, using the Content-Type charset, else the byte order mark,
   XML prolog or meta tag, else UTF-8."
  [^bytes data content-type]
  (let [head (String. data 0 (int (min 1024 (alength data))) "ISO-8859-1")
        charset (or (charset-named (second (re-find #"(?i)charset\s*=\s*\"?([\w.:-]+)" (str content-type))))
                    (cond
                      (str/starts-with? head "\u00ef\u00bb\u00bf") (Charset/forName "UTF-8")
                      (str/starts-with? head "\u00fe\u00ff") (Charset/forName "UTF-16")
                      (str/starts-with? head "\u00ff\u00fe") (Charset/forName "UTF-16"))
                    (charset-named (second (re-find #"^\s*<\?xml[^>]*encoding\s*=\s*[\"']([\w.:-]+)" head)))
                    (charset-named (second (re-find #"(?i)<meta[^>]+charset\s*=\s*[\"']?([\w.:-]+)" head)))
                    (Charset/forName "UTF-8"))]
    (str/replace (String. data ^Charset charset) #"^\ufeff" "")))

(defn- status-message [status host]
  (cond
    (= status 404) (str "There's nothing at that address on " host " (404).")
    (= status 410) (str "That page on " host " has been removed (410).")
    (#{401 403} status) (str host " refused the request (" status ").")
    (= status 429) (str host " is limiting requests (429). Try again later.")
    (>= status 500) (str host " had a server error (" status "). Try again later.")
    :else (str host " answered with an unexpected status (" status ").")))

(defn fetch-url
  "GETs an http(s) URL, conditionally when given :etag or :last-modified.
   Returns {:status 200-or-304 :body :url :etag :last-modified}; anything else
   throws ex-info whose message can be shown to the user."
  [url {:keys [etag last-modified]}]
  (let [^URI uri (try (URI. url) (catch Exception _ nil))
        host (some-> uri .getHost)]
    (when-not (and host (#{"http" "https"} (str/lower-case (str (.getScheme uri)))))
      (fail "That doesn't look like a web address." {:url url}))
    (try
      (let [deadline (+ (System/currentTimeMillis) timeout-ms)
            {:keys [status headers body] :as response}
            (send-request url (cond-> {"User-Agent" "op-reader/0.1"
                                       "Accept-Encoding" "gzip"
                                       "Accept" "application/atom+xml, application/rss+xml, application/feed+json, text/html;q=0.9, */*;q=0.8"}
                                etag (assoc "If-None-Match" etag)
                                last-modified (assoc "If-Modified-Since" last-modified)))
            result {:status status
                    :url (:url response url)
                    ;; only a 304 keeps the old validators; a new body has its own
                    :etag (headers "etag" (when (= status 304) etag))
                    :last-modified (headers "last-modified" (when (= status 304) last-modified))}]
        (with-open [^InputStream in (or body (InputStream/nullInputStream))]
          (case (long status)
            304 result
            200 (let [gzip? (= "gzip" (some-> (headers "content-encoding") str/lower-case))]
                  (assoc result :body (decode (read-capped in gzip? deadline host)
                                              (headers "content-type"))))
            (fail (status-message status host) {:status status}))))
      (catch clojure.lang.ExceptionInfo e (throw e))
      (catch HttpTimeoutException _
        (fail (str host " took too long to answer.") {}))
      (catch InterruptedException e (throw e))
      (catch Exception _
        (fail (str "Couldn't reach " host ". Check the address and your connection.") {})))))

(def ^:private usual-paths
  ["feed" "rss" "atom.xml" "feed.xml" "rss.xml" "index.xml"])

(defn- guesses
  "Common feed addresses at the site root and beside the given page."
  [url]
  (let [uri (URI. url)
        root (.resolve uri "/")
        folder (URI. (str (str/replace (str/replace url #"[?#].*$" "") #"/$" "") "/"))]
    (distinct (for [base [root folder]
                    path usual-paths]
                (str (.resolve ^URI base ^String path))))))

(defn- try-feed
  "The feed at `url`, or nil."
  [url]
  (try
    (let [{:keys [body etag last-modified] final :url} (fetch-url url {})]
      (when-let [parsed (some-> body (feed/parse final))]
        {:url final :parsed parsed :etag etag :last-modified last-modified}))
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn find-feed
  "Accepts a feed, any page of a blog or a bare domain, and returns
   {:url :parsed :etag :last-modified}."
  [input]
  (let [input (str/trim input)
        url (if (re-find #"(?i)^[a-z][a-z0-9+.-]*://" input) input (str "https://" input))
        {:keys [body etag last-modified] final :url} (fetch-url url {})]
    (if-let [parsed (feed/parse body final)]
      {:url final :parsed parsed :etag etag :last-modified last-modified}
      (or (some try-feed (distinct (concat (feed/discover body final) (guesses final))))
          (fail (str "Couldn't find a feed at " (.getHost (URI. final))
                     ". If you know the feed's own address, paste that.")
                {:url url})))))
