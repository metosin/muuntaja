(ns muuntaja.formats-perf-test
  "Format-level encoder benchmarks: each encoder, writing to a ring response
  stream either as `byte[]` (`EncodeToBytes`) or as a
  `StreamableResponse` (`EncodeToOutputStream`). `core-perf-test` covers
  end-to-end middleware/interceptor performance."
  (:require [clojure.test :refer [deftest is testing]]
            [criterium.core :as cc]
            [muuntaja.test_utils :refer [title]]
            [muuntaja.format.core :as core]
            [muuntaja.format.json :as json-format]
            [muuntaja.format.cheshire :as cheshire-format]
            [muuntaja.format.charred :as charred-format]
            [muuntaja.format.transit :as transit-format]
            [muuntaja.format.edn :as edn-format]
            [muuntaja.protocols :as mp]
            [ring.core.protocols :as protocols])
  (:import (java.io ByteArrayOutputStream)))

(set! *warn-on-reflection* true)

;;
;; start repl with `lein perf repl`
;;

(def +data+ {:kikka 2})
(def +json-string+ "{\"kikka\":2}")
(def +transit-string+ "[\"^ \",\"~:kikka\",2]")
(def +edn-string+ "{:kikka 2}")

(def +charset+ "utf-8")

(def +encoders+
  [["json (jsonista)" (json-format/encoder {}) +json-string+]
   ["json (cheshire)" (cheshire-format/encoder {}) +json-string+]
   ["json (charred)" (charred-format/encoder {}) +json-string+]
   ["transit-json" (transit-format/encoder :json {}) +transit-string+]
   ["edn" (edn-format/encoder {}) +edn-string+]])

(defn- ring-write ^ByteArrayOutputStream [body]
  (let [baos (ByteArrayOutputStream. 16384)]
    (protocols/write-body-to-stream body {} baos)
    baos))

(defn- ->str [^ByteArrayOutputStream baos]
  (.toString baos ^String +charset+))

(defn- bytes-call [encoder]
  #(ring-write (core/encode-to-bytes encoder +data+ +charset+)))

(defn- output-stream-call [encoder]
  #(ring-write (mp/->StreamableResponse
                 (core/encode-to-output-stream encoder +data+ +charset+))))

(defn- cases []
  (for [[label encoder expected] +encoders+
        [mode make-call] [["bytes" bytes-call]
                          ["output-stream" output-stream-call]]]
    {:title (str "ring: " label ": " mode)
     :call (make-call encoder)
     :expected expected}))

;; Runs every case once, so the benchmarks don't silently break again.
(deftest encoders-test
  (doseq [{:keys [call expected] :as c} (cases)]
    (testing (:title c)
      (is (= expected (->str (call)))))))

(defn encode-ring []
  (doseq [{:keys [call expected] :as c} (cases)]
    (title (:title c))
    (assert (= expected (->str (call))))
    (cc/quick-bench (call))))

(comment
  (encode-ring)
  ;; quick-bench means, i7-5820K, Java 21 (bytes / output-stream):
  ;; json (jsonista)  2.7µs / 2.8µs
  ;; json (cheshire)  3.1µs / 4.3µs
  ;; json (charred)   8.6µs / 8.2µs
  ;; transit-json     8.8µs / 8.4µs
  ;; edn              2.6µs / 3.2µs
  )
