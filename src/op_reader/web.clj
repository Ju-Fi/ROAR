(ns op-reader.web
  "The ring handler: routing, the security rules of the web contract, static
   files and the JSON API. All data goes through op-reader.app."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [op-reader.app :as app]
            [op-reader.html :as html]
            [op-reader.web.feed :as feed]
            [op-reader.web.forms :as forms]
            [op-reader.web.post :as post]
            [op-reader.web.ui :as ui]
            [op-reader.web.views :as views])
  (:import (java.io InputStream)
           (java.net URLDecoder)
           (java.security MessageDigest)))

(def ^:private max-json-bytes (* 64 1024))
(def ^:private max-opml-bytes (* 5 1024 1024))

(def ^:private csp
  (str "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
       "img-src * data:; media-src *; font-src 'self'; connect-src 'self'; "
       "manifest-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'"))

(def ^:private security-headers
  {"Content-Security-Policy" csp
   "X-Content-Type-Options" "nosniff"
   "Referrer-Policy" "no-referrer"})

(defn- now-ms [] (System/currentTimeMillis))

;; ---------------------------------------------------------------- responses

(defn- respond
  ([status content-type body] (respond status content-type body nil))
  ([status content-type body headers]
   {:status status
    :headers (merge {"Content-Type" content-type "Cache-Control" "no-store"} headers)
    :body body}))

(defn- html-page
  ([body] (html-page 200 body))
  ([status body] (respond status "text/html; charset=utf-8" body)))

(defn- json-response
  ([data] (json-response 200 data))
  ([status data] (respond status "application/json; charset=utf-8" (json/write-str data))))

(defn- redirect [location]
  {:status 303 :headers {"Location" location "Cache-Control" "no-store"} :body ""})

(defn- not-found []
  (html-page 404 (forms/message "Not found" "There’s nothing at this address.")))

(defn- fail!
  "Abort the request with a status and a message fit to show the user."
  [status message]
  (throw (ex-info message {::status status})))

;; ---------------------------------------------------------------- security

(def ^:private host-pattern
  #"(?i)(\[[0-9a-f:.]+\]|[a-z0-9._-]+)(?::\d{1,5})?")

(def ^:private local-hosts #{"localhost" "127.0.0.1" "[::1]"})

(defn- allowed-host?
  "Refusing unknown names is what stops DNS rebinding."
  [allowed host]
  (if-let [[whole hostname] (re-matches host-pattern (str host))]
    (let [names (into local-hosts (map str/lower-case) allowed)]
      (boolean (or (names (str/lower-case hostname))
                   (names (str/lower-case whole)))))
    false))

(defn- authority
  "Host with any default port removed, for comparing Origin with Host."
  [s]
  (some-> s str/lower-case (str/replace #":(80|443)$" "")))

(defn- same-origin?
  [{:keys [headers]}]
  (or (= "same-origin" (get headers "sec-fetch-site"))
      (when-let [[_ origin-authority] (some->> (get headers "origin")
                                               (re-matches #"(?i)https?://([^/]+)"))]
        (= (authority origin-authority) (authority (get headers "host"))))))

(defn- secret=
  "Constant-time comparison so the share token cannot be guessed by timing."
  [a b]
  (MessageDigest/isEqual (.getBytes (str a) "UTF-8") (.getBytes (str b) "UTF-8")))

;; ---------------------------------------------------------------- requests

(defn- url-decode [s]
  (try (URLDecoder/decode (str s) "UTF-8")
       (catch IllegalArgumentException _ (str s))))

(defn- query-params [{:keys [query-string]}]
  (into {}
        (for [pair (str/split (str query-string) #"&")
              :when (seq pair)
              :let [[k v] (str/split pair #"=" 2)]]
          [(url-decode k) (url-decode v)])))

(defn- read-body
  "The body as a string, refusing anything over `limit` without buffering it."
  [{:keys [^InputStream body]} limit]
  (if body
    (let [bytes (.readNBytes body (inc limit))]
      (when (> (alength bytes) limit)
        (fail! 413 "That’s too big."))
      (String. bytes "UTF-8"))
    ""))

(defn- read-json
  "The JSON object in the body; an empty body counts as {}."
  [request]
  (let [s (read-body request max-json-bytes)
        data (if (str/blank? s)
               {}
               (try (json/read-str s :key-fn keyword)
                    (catch Exception _ (fail! 400 "That wasn’t valid JSON."))
                    (catch StackOverflowError _ (fail! 400 "That wasn’t valid JSON."))))]
    (when-not (map? data)
      (fail! 400 "Expected a JSON object."))
    data))

(defn- require-string [data k max-length]
  (let [v (get data k)]
    (when-not (and (string? v) (<= (count v) max-length))
      (fail! 400 (str "Missing or invalid " (name k) ".")))
    v))

(defn- id-param [s]
  (or (parse-long s) (fail! 404 "Not found.")))

;; ---------------------------------------------------------------- static

(def ^:private content-types
  {"css" "text/css; charset=utf-8"
   "js" "text/javascript; charset=utf-8"
   "svg" "image/svg+xml"
   "woff2" "font/woff2"
   "woff" "font/woff"
   "ttf" "font/ttf"
   "png" "image/png"})

(defn- static-file
  "A file under resources/public. The path is checked against a whitelist of
   characters and segments, so no encoding trick can climb out."
  [path query]
  (let [segments (str/split path #"/" -1)
        extension (some-> (re-find #"\.([a-z0-9]+)$" path) second)
        content-type (content-types extension)]
    (if-let [resource (and content-type
                           (re-matches #"[A-Za-z0-9_./-]+" path)
                           (not-any? #{"" "." ".."} segments)
                           (io/resource (str "public/" path)))]
      (respond 200 content-type (io/input-stream resource)
               {"Cache-Control" (if (get query "v")
                                  "public, max-age=31536000, immutable"
                                  "public, max-age=3600")})
      (not-found))))

(defn- manifest
  "Built per install because the share target carries the private token."
  [db]
  (respond 200 "application/manifest+json; charset=utf-8"
           (json/write-str
            {:name "op-reader"
             :short_name "op-reader"
             :description "An RSS reader without unread counts"
             :start_url "/"
             :scope "/"
             :display "standalone"
             :background_color "#fbfaf7"
             :theme_color "#2f5d8c"
             :icons [{:src "/static/icons/icon.svg" :sizes "any" :type "image/svg+xml"
                      :purpose "any maskable"}]
             :share_target {:action (str "/share/" (app/share-token db))
                            :method "GET"
                            :params {:title "title" :text "text" :url "url"}}}
            :escape-slash false)))

;; ---------------------------------------------------------------- pages

(defn- origin-of
  "Where the browser thinks we are, for links that must be absolute."
  [{:keys [headers scheme]}]
  (let [forwarded (get headers "x-forwarded-proto")]
    (str (if (#{"http" "https"} forwarded) forwarded (name (or scheme :http)))
         "://" (get headers "host"))))

(defn- feed-page [db id query]
  (let [now (now-ms)]
    (if-let [data (app/feed-page db now id)]
      (html-page (feed/page now data (get query "added")))
      (not-found))))

(defn- page-visit?
  "Whether a GET is someone actually looking at the page. Any site, or an image
   in a feed, can make the browser request an address, and browsers fetch ahead;
   neither may count as reading. Browsers too old to say are believed."
  [{:keys [headers]}]
  (let [{dest "sec-fetch-dest" site "sec-fetch-site" accept "accept"
         sec-purpose "sec-purpose" purpose "purpose"} headers]
    (and (or (nil? dest) (= "document" dest))
         (not= "cross-site" site)
         (not (str/includes? (str sec-purpose " " purpose) "prefetch"))
         ;; Sec-Fetch headers are not sent over plain HTTP to another machine,
         ;; but an image request never asks for HTML
         (or (nil? accept) (str/includes? accept "text/html")))))

(defn- post-page
  "Visiting the page is what opens a post."
  [db request id]
  (let [now (now-ms)]
    (if-let [p (app/post db now id)]
      (let [body (some-> (:content-html p) (html/render (:url p)))]
        (when (page-visit? request)
          (app/open-post! db now id))
        (html-page (post/page now p body)))
      (not-found))))

(defn- trim-punctuation
  "A URL lifted out of a sentence without the punctuation that followed it. A
   closing bracket stays when the URL itself opened it."
  [url]
  (let [c (last url)
        opener ({\) \( \] \[ \} \{} c)
        occurrences (fn [ch] (count (filter #{ch} url)))]
    (if (or (#{\. \, \; \: \! \? \u2019 \u201d \u00bb} c)
            (and opener (> (occurrences c) (occurrences opener))))
      (recur (subs url 0 (dec (count url))))
      url)))

(defn- shared-address
  "Share sheets disagree about which field holds the address: take the first
   web address in `url` or `text`, else either one that looks like a domain."
  [{:strs [url text title]}]
  (or (some->> url str/trim (re-matches #"(?i)https?://\S+"))
      (some #(some->> % (re-find #"(?i)https?://[^\s<>\"']+") trim-punctuation) [url text title])
      (some #(when (forms/looks-like-address? %) (str/trim %)) [url text])))

(defn- share
  "Subscribes at once when the token is right; otherwise only asks."
  [db token query]
  (let [address (shared-address query)]
    (cond
      (nil? address)
      (html-page 400 (forms/message "Nothing to subscribe to"
                                    "What was shared didn’t contain a web address."))

      (not (secret= token (app/share-token db)))
      (html-page 403 (forms/share-confirm address))

      :else
      (try
        (let [{:keys [feed new?]} (app/subscribe! db (now-ms) address)]
          (redirect (str "/feed/" (:id feed) "?added=" (if new? 1 0))))
        (catch clojure.lang.ExceptionInfo e
          (html-page 422 (forms/message "Couldn’t subscribe" (ex-message e))))))))

(defn- search-page [db query]
  (let [q (str (get query "q"))
        now (now-ms)]
    (html-page (forms/search now (app/share-token db) q (app/search db now q)))))

;; ---------------------------------------------------------------- JSON API

(defn- search-api
  "Only what the typeahead shows."
  [db query]
  (let [now (now-ms)
        {:keys [feeds posts directory]} (app/search db now (str (get query "q")))]
    (json-response
     {:feeds (for [f feeds]
               {:id (:id f) :title (ui/feed-name f) :domain (ui/domain (:site-url f))})
      :posts (for [p posts]
               {:id (:id p) :title (ui/post-title p) :feed (:feed-title p)
                :age (ui/age now (:published-at p))})
      :directory (for [{:keys [title url site-url]} directory]
                   {:title title :url url :domain (ui/domain (or site-url url))})})))

(def ^:private ok {:ok true})

(defn- progress! [db id {:keys [fraction position] :as data}]
  (when-not (and (number? fraction) (<= 0 fraction 1))
    (fail! 400 "Invalid fraction."))
  (when-not (and (string? position) (re-matches #"\d{1,7}:\d{1,7}" position))
    (fail! 400 "Invalid position."))
  (app/progress! db (now-ms) id (select-keys data [:fraction :position]))
  ok)

(defn- rate! [db id {:keys [rating]}]
  (when-not (#{-1 0 1} rating)
    (fail! 400 "Invalid rating."))
  {:suggestion (app/rate! db (now-ms) id rating)})

(defn- suggestion-from
  "The suggestion exactly as the client was given it."
  [data]
  (select-keys data [:feed-id :field :op :value]))

(defn- subscribe! [db data]
  (let [input (str/trim (require-string data :input 2000))
        _ (when (str/blank? input) (fail! 400 "Type or paste an address first."))
        {:keys [feed new?]} (app/subscribe! db (now-ms) input)]
    {:id (:id feed) :title (ui/feed-name feed) :new (boolean new?)}))

(defn- settings! [db data]
  (doseq [k [:slider :posts-per-feed :threshold]
          :when (contains? data k)]
    (when-not (number? (get data k))
      (fail! 400 "Settings must be numbers."))
    (app/set-setting! db k (get data k)))
  (app/settings db))

(defn- feed-action [db id action data]
  (case action
    "level" (let [level (require-string data :level 20)]
              (when-not (or (= "auto" level) (some #(= level (first %)) ui/levels))
                (fail! 400 "Unknown level."))
              (app/set-level! db (now-ms) id level)
              ok)
    "rename" (do (app/rename-feed! db id (str/trim (require-string data :title 300))) ok)
    "unsubscribe" (do (app/unsubscribe! db id) ok)
    "resubscribe" (do (app/resubscribe! db id) ok)))

(defn- import!
  "Imports an OPML body, then lets the server start fetching what it added."
  [db request on-import]
  (let [result (app/import-opml! db (now-ms) (read-body request max-opml-bytes))]
    (when (and on-import (pos? (:added result)))
      (on-import))
    result))

(defn- api
  "POST routes. Returns the response data, or nil for an unknown route."
  [db {:keys [on-import]} request segments]
  (if (= ["import"] segments)
    (import! db request on-import)
    (let [data (read-json request)]
      (case (count segments)
        1 (case (first segments)
            "rules" {:rule (app/add-rule! db (suggestion-from data))}
            "subscribe" (subscribe! db data)
            "settings" (settings! db data)
            nil)
        2 (let [[a b] segments]
            (cond
              (= "rules" a) (do (app/update-rule! db (id-param b) (select-keys data [:op :value])) ok)
              (= ["suggestions" "dismiss"] segments)
              (do (app/dismiss-suggestion! db (suggestion-from data)) ok)))
        3 (let [[a b c] segments]
            (cond
              (and (= "post" a) (= "progress" c)) (progress! db (id-param b) data)
              (and (= "post" a) (= "rate" c)) (rate! db (id-param b) data)
              (and (= "rules" a) (= "delete" c)) (do (app/delete-rule! db (id-param b)) ok)
              (and (= "feed" a) (#{"level" "rename" "unsubscribe" "resubscribe"} c))
              (feed-action db (id-param b) c data)))
        nil))))

;; ---------------------------------------------------------------- routing

(defn- get-route [db request segments query]
  (let [[a b] segments]
    (case (count segments)
      0 (let [now (now-ms)] (html-page (views/menu now (app/menu db now))))
      1 (case a
          "shelves" (let [now (now-ms)] (html-page (views/shelves now (app/shelves db now))))
          "picks" (let [now (now-ms)] (html-page (views/picks now (app/picks db now))))
          "levels" (html-page (views/levels (app/levels db)))
          "add" (html-page (forms/add (origin-of request) (app/share-token db)))
          "settings" (html-page (forms/settings (app/settings db)))
          "search" (search-page db query)
          "manifest.webmanifest" (manifest db)
          "export.opml" (respond 200 "text/x-opml; charset=utf-8" (app/export-opml db)
                                 {"Content-Disposition" "attachment; filename=\"op-reader.opml\""})
          (not-found))
      2 (case a
          "feed" (if-let [id (parse-long b)] (feed-page db id query) (not-found))
          "post" (if-let [id (parse-long b)] (post-page db request id) (not-found))
          "share" (share db b query)
          "api" (if (= "search" b) (search-api db query) (not-found))
          (not-found))
      (not-found))))

(defn- route [db opts {:keys [request-method uri] :as request}]
  (let [query (query-params request)
        static (when (str/starts-with? uri "/static/") (subs uri (count "/static/")))
        segments (vec (remove str/blank? (str/split uri #"/")))]
    (case request-method
      :get (if static
             (static-file static query)
             (get-route db request segments query))
      :post (cond
              (not (same-origin? request))
              (json-response 403 {:error "That request didn’t come from op-reader."})

              (= "api" (first segments))
              (if-let [data (api db opts request (subvec segments 1))]
                (json-response data)
                (json-response 404 {:error "Not found."}))

              :else (not-found))
      (respond 405 "text/plain; charset=utf-8" "Method not allowed" {"Allow" "GET, POST"}))))

(defn- error-response
  "Failures keep their human message; anything unexpected is logged and hidden."
  [{:keys [uri]} ^Throwable e]
  (let [{::keys [status] :keys [type]} (ex-data e)
        expected? (instance? clojure.lang.ExceptionInfo e)
        status (or status (cond (= :invalid type) 400 expected? 422 :else 500))
        message (if expected? (ex-message e) "Something went wrong in op-reader. The terminal it runs in has the details.")]
    (when-not expected?
      (binding [*out* *err*]
        (println "Error handling" uri)
        (.printStackTrace e (java.io.PrintWriter. ^java.io.Writer *err* true))))
    (if (str/starts-with? (str uri) "/api/")
      (json-response status {:error message})
      (html-page status (forms/message "That didn’t work" message)))))

(defn handler
  "Ring handler over `db`. `:allowed-hosts` adds names beyond the local ones
   that may appear in the Host header; `:on-import` is called after an OPML
   import added blogs."
  [db {:keys [allowed-hosts] :as opts}]
  (fn [request]
    (-> (if (allowed-host? allowed-hosts (get-in request [:headers "host"]))
          (try (route db opts request)
               (catch Exception e (error-response request e))
               ;; hostile nesting in a post must still get the normal error page
               (catch StackOverflowError e (error-response request e)))
          (respond 403 "text/plain; charset=utf-8"
                   "This host name isn’t allowed. Start op-reader with --allow-host."))
        (update :headers merge security-headers))))
