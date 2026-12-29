(ns op-reader.model
  "The predicted score: a small logistic regression over binary features.
   Deliberately tiny, so it can be retrained whenever a signal arrives."
  (:require [clojure.string :as str]))

(def prior
  "Probability assumed with no evidence; it maps to a score of exactly 3.5."
  0.625)

(def ^:private bias (Math/log (/ prior (- 1.0 prior))))
(def ^:private l2 1.0)
(def ^:private iterations 60)

(def stopwords
  "Words too common to say anything on their own."
  #{"a" "about" "after" "all" "also" "am" "an" "and" "any" "are" "as" "at" "be" "been" "being"
    "but" "by" "can" "could" "did" "do" "does" "for" "from" "had" "has" "have" "he" "her" "here"
    "his" "how" "i" "if" "in" "into" "is" "it" "its" "just" "more" "most" "my" "new" "no" "not"
    "of" "on" "one" "or" "our" "out" "over" "part" "she" "so" "some" "than" "that" "the" "their"
    "them" "then" "there" "these" "they" "this" "those" "to" "too" "up" "us" "was" "we" "were"
    "what" "when" "where" "which" "who" "why" "will" "with" "would" "you" "your"})

(defn title-words
  "Lower-cased words of a title, keeping apostrophes inside words."
  [title]
  (re-seq #"[\p{L}\p{N}]+(?:['’][\p{L}\p{N}]+)*" (str/lower-case (or title ""))))

(defn- length-bucket [words]
  (cond (< words 300) "xs" (< words 1000) "s" (< words 3000) "m" :else "l"))

(defn features
  "The binary features of a post in a feed. Words and tags count both globally
   and per feed, so taste can differ between blogs."
  [post feed]
  (let [f (str (:id feed))
        words (vec (title-words (:title post)))
        terms (concat (for [w words :when (not (stopwords w))] (str "w:" w))
                      (map (fn [a b] (str "b:" a " " b)) words (rest words))
                      (for [t (:tags post)] (str "t:" (str/lower-case t))))]
    (-> [(str "feed:" f)
         (str "len:" (length-bucket (or (:word-count post) 0)) "@" f)]
        (cond-> (seq (:author post)) (conj (str "by:" (str/lower-case (:author post)))))
        (into (distinct) terms)
        (into (comp (distinct) (map #(str % "@" f))) terms))))

(defn examples-for
  "The training examples one post contributes. `post` needs :rating, :opened-at,
   :read-fraction, :published-at; `feed` needs :id and :added-at. `slider` is
   0 (trust ratings) to 1 (trust reading habits)."
  [post feed slider now]
  (let [{:keys [rating opened-at read-fraction published-at]} post
        day 86400000
        explicit (when (contains? #{1 -1} rating)
                   {:y (if (= 1 rating) 1.0 0.0) :weight (* 2.0 (- 1.0 slider))})
        fraction (or read-fraction 0)
        implicit (cond
                   (and opened-at (>= fraction 0.5)) {:y 1.0 :weight slider}
                   (and opened-at (< fraction 0.15) (>= (- now opened-at) day))
                   {:y 0.0 :weight (* 0.5 slider)}
                   (and (not opened-at)
                        (<= (* 14 day) (- now published-at) (* 90 day))
                        (> published-at (:added-at feed 0)))
                   {:y 0.0 :weight (* 0.2 slider)})]
    (for [e [explicit implicit]
          :when (and e (pos? (:weight e)))]
      (assoc e :post post :feed feed))))

(defn train
  "Fits weights to examples of {:post :feed :y :weight}. Each step is a
   majorised Newton step per feature, so it cannot diverge and needs no
   learning rate."
  [examples]
  (let [index (java.util.HashMap.)
        xs (mapv (fn [{:keys [post feed]}]
                   (int-array
                    (for [name (features post feed)]
                      (or (.get index name)
                          (let [i (.size index)] (.put index name i) i)))))
                 examples)
        n (count xs)
        d (.size index)
        ys (double-array (map :y examples))
        ws (double-array (map :weight examples))
        curvature (double-array d l2)
        weights (double-array d)
        gradient (double-array d)]
    (dotimes [i n]
      (let [^ints x (nth xs i)
            k (alength x)
            h (* 0.25 (aget ws i) k)]
        (dotimes [j k]
          (let [f (aget x j)]
            (aset curvature f (+ (aget curvature f) h))))))
    (dotimes [_ iterations]
      (dotimes [f d] (aset gradient f (* l2 (aget weights f))))
      (dotimes [i n]
        (let [^ints x (nth xs i)
              k (alength x)
              z (loop [j 0, z (double bias)]
                  (if (< j k) (recur (inc j) (+ z (aget weights (aget x j)))) z))
              err (* (aget ws i) (- (/ 1.0 (+ 1.0 (Math/exp (- z)))) (aget ys i)))]
          (dotimes [j k]
            (let [f (aget x j)]
              (aset gradient f (+ (aget gradient f) err))))))
      (dotimes [f d]
        (aset weights f (- (aget weights f) (/ (aget gradient f) (aget curvature f))))))
    {:weights (into {} (for [[name i] index] [name (aget weights (int i))]))}))

(defn score
  "Predicted score from 1 to 5. Rounded so that no evidence is exactly 3.5,
   which must count as reaching the default threshold."
  [model post feed]
  (let [weights (:weights model)
        z (reduce (fn [z f] (+ z (double (get weights f 0.0)))) bias (features post feed))
        p (/ 1.0 (+ 1.0 (Math/exp (- z))))]
    (/ (Math/rint (* 1e9 (+ 1.0 (* 4.0 p)))) 1e9)))
