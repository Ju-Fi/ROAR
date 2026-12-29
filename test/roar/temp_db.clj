(ns roar.temp-db
  "A throwaway SQLite file for each test."
  (:require [roar.app :as app]
            [roar.db :as db]))

(def ^:dynamic *db* nil)

(defn settle-models!
  "Waits for score models still training in the background, so that none is left
   reading a database about to be deleted."
  []
  (doseq [{:keys [training]} (vals @@#'app/models)]
    @training))

(defn call-with-db [f]
  (let [file (java.io.File/createTempFile "roar-test" ".db")]
    (try
      (binding [*db* (db/open (str file))]
        (f))
      (finally
        (settle-models!)
        (doseq [suffix ["" "-wal" "-shm"]]
          (.delete (java.io.File. (str file suffix))))))))
