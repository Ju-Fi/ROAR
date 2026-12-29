(ns op-reader.refresh
  "Keeps subscriptions current in the background."
  (:require [op-reader.app :as app]
            [op-reader.feed :as feed]
            [op-reader.fetch :as fetch])
  (:import (java.util.concurrent Callable ExecutorService Executors ScheduledExecutorService TimeUnit)))

(def interval-minutes 30)
(def ^:private parallel 6)

(defn- refresh-feed!
  "Polls one feed. Its failure is noted on it and goes no further, so that one
   broken blog never holds up the rest."
  [db {:keys [id url etag last-modified]}]
  (try
    (let [response (fetch/fetch-url url {:etag etag :last-modified last-modified})]
      (if (= 304 (:status response))
        (app/record-fetch! db id nil)
        (if-let [parsed (feed/parse (:body response) (:url response))]
          (app/store-fetched! db (System/currentTimeMillis) id parsed response)
          (app/record-fetch! db id "That address no longer returns a feed."))))
    (catch InterruptedException e (throw e))
    (catch Exception e
      (app/record-fetch! db id (or (ex-message e) "Something went wrong reading this feed.")))))

(def ^:private round-lock
  "Keeps the scheduled round and a fetch after an import from overlapping."
  (Object.))

(defn- poll!
  "Polls the feeds, at most six at once. The round as a whole is bounded too:
   one fetch that never returns must not stop every round after it."
  [db feeds]
  (let [^ExecutorService pool (Executors/newFixedThreadPool parallel)
        ;; each fetch gives up by itself well within three timeouts
        budget-ms (* 3 fetch/timeout-ms (inc (quot (count feeds) parallel)))]
    (try
      (.invokeAll pool (mapv (fn [f] ^Callable (fn [] (refresh-feed! db f))) feeds)
                  budget-ms TimeUnit/MILLISECONDS)
      (finally (.shutdownNow pool)))))

(defn refresh-all!
  "Polls every subscribed feed, then tidies."
  [db]
  (locking round-lock
    (poll! db (app/refreshable-feeds db))
    (app/tidy! db (System/currentTimeMillis))))

(defn refresh-new!
  "Polls only the feeds never fetched, so that imported blogs fill up at once
   rather than at the next round."
  [db]
  (locking round-lock
    (poll! db (app/unfetched-feeds db))))

(defn start!
  "Refreshes now and every half hour after; returns a function that stops."
  [db]
  (let [^ScheduledExecutorService timer (Executors/newSingleThreadScheduledExecutor)]
    (.scheduleWithFixedDelay timer
                             (fn []
                               ;; an escaped exception would silently end the schedule
                               (try (refresh-all! db)
                                    (catch InterruptedException _ nil)
                                    (catch Exception e
                                      (binding [*out* *err*]
                                        (println "Refresh failed:" (ex-message e))))))
                             0 interval-minutes TimeUnit/MINUTES)
    (fn [] (.shutdownNow timer) nil)))
