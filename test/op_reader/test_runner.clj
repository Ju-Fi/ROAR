(ns op-reader.test-runner
  "Runs test namespaces. With no args, runs every *_test.clj under test/;
   otherwise only the namespaces named, so suites can run in parallel processes."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]))

(defn- all-test-nses []
  (->> (file-seq (io/file "test/op_reader"))
       (map #(.getName ^java.io.File %))
       (filter #(str/ends-with? % "_test.clj"))
       sort
       (map #(symbol (str "op-reader." (-> % (str/replace #"\.clj$" "") (str/replace "_" "-")))))))

(defn -main [& args]
  (let [nses (if (seq args) (map symbol args) (all-test-nses))]
    (apply require nses)
    (let [{:keys [fail error test]} (apply t/run-tests nses)]
      (shutdown-agents)
      (System/exit (if (and (pos? test) (zero? (+ fail error))) 0 1)))))
