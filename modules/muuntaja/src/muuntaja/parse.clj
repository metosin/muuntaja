(ns muuntaja.parse
  (:require [clojure.string :as str])
  (:import (java.util.concurrent ConcurrentHashMap)))

;;
;; Cache
;;

(defn fast-memoize [size f]
  (let [size (int size)
        cache (ConcurrentHashMap. size 0.8 4)
        sentinel (Object.)
        miss (Object.)
        cache! (fn [args]
                 (let [value (or (apply f args) miss)]
                   (when (> (.size cache) size)
                     (.clear cache))
                   (.putIfAbsent cache args value)
                   (if (identical? value miss)
                     nil
                     value)))]
    (fn [& args]
      (let [cached (.getOrDefault cache args sentinel)]
        (cond
          (identical? cached sentinel) (cache! args)
          (identical? cached miss) nil
          :else cached)))))

;;
;; Parse content-type
;;

(defn- unquote-value ^String [^String s]
  (if (and (> (.length s) 1) (.startsWith s "\"") (.endsWith s "\""))
    (.substring s 1 (dec (.length s)))
    s))

(defn- extract-charset
  "Returns the charset parameter from a lower-cased parameter string,
  e.g. \"boundary=x; charset=utf-8\". Parameters can be in any order and
  the value can be quoted. Empty charset is treated as missing."
  [^String s]
  ;; Results are usually cached, but headers with a (unique) multipart boundary
  ;; are parsed on every request. Scanning the string with .indexOf instead of
  ;; the regex split would be faster (~0.3µs vs ~0.9µs per multipart header),
  ;; but likely harder to read.
  (some (fn [^String param]
          (let [param (.trim param)]
            (when (.startsWith param "charset=")
              (let [charset (.trim (unquote-value (.trim (subs param 8))))]
                (when-not (.isEmpty charset)
                  charset)))))
        (str/split s #";")))

(defn parse-content-type [^String s]
  (let [i (.indexOf s ";")]
    (if (neg? i)
      [(.trim s) nil]
      [(.trim (.substring s 0 i)) (extract-charset (.toLowerCase (.substring s (inc i))))])))

;;
;; Parse accept (ported from ring-middleware-format and liberator)
;; https://github.com/clojure-liberator/liberator/blob/master/src/liberator/conneg.clj#L13
;;

(def ^:private accept-fragment-re
  #"^\s*((\*|[^()<>@,;:\"/\[\]?={}         ]+)/(\*|[^()<>@,;:\"/\[\]?={}         ]+))$")

(def ^:private accept-fragment-param-re
  #"([^()<>@,;:\"/\[\]?={} 	]+)=([^()<>@,;:\"/\[\]?={} 	]+|\"[^\"]*\")$")

(defn- parse-q [s]
  (try
    (->> (Double/parseDouble s)
         (min 1)
         (max 0))
    (catch NumberFormatException e
      nil)))

(defn- sort-by-check
  [by check headers]
  (sort-by by (fn [a b]
                (cond (= (= a check) (= b check)) 0
                      (= a check) 1
                      :else -1))
           headers))

(defn parse-accept
  "Parse Accept headers into a sorted sequence of content-types.
  \"application/json;level=1;q=0.4\"
  => (\"application/json\"})"
  [accept-header]
  (if accept-header
    (->> (map (fn [fragment]
                (let [[media-range & params-list] (str/split fragment #"\s*;\s*")
                      type (second (re-matches accept-fragment-re media-range))]
                  (-> (reduce (fn [m s]
                                (if-let [[k v] (seq (rest (re-matches accept-fragment-param-re s)))]
                                  (if (= "q" k)
                                    (update-in m [:q] #(or % (parse-q v)))
                                    (assoc m (keyword k) v))
                                  m))
                              {:type type}
                              params-list)
                      (update-in [:q] #(or % 1.0)))))
              (str/split accept-header #"[\s\n\r]*,[\s\n\r]*"))
         (sort-by-check :type "*/*")
         (sort-by :q >)
         (map :type))))

(defn- reverse-compare [x y] (compare y x))

(defn parse-accept-charset [^String s]
  (if s
    (let [segments (str/split s #",")
          choices (for [segment segments
                        :when (not (empty? segment))
                        :let [[_ charset qs] (re-find #"([^;]+)(?:;\s*q\s*=\s*([0-9\.]+))?" segment)]
                        :when charset
                        :let [qscore (try
                                       (Double/parseDouble (str/trim qs))
                                       (catch Exception e 1))]]
                    [(str/trim charset) qscore])]
      (->> choices
           (sort-by second reverse-compare)
           (map first)
           (map str/lower-case)))))
