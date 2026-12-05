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

(defn- ring-write [body]
  (let [baos (ByteArrayOutputStream. 16384)]
    (protocols/write-body-to-stream body {} baos)
    (.toString baos ^String +charset+)))

(defn- bytes-call [encoder]
  #(ring-write (core/encode-to-bytes encoder +data+ +charset+)))

(defn- output-stream-call [encoder]
  #(ring-write (mp/->StreamableResponse
                 (core/encode-to-output-stream encoder +data+ +charset+))))

(defn- cases []
  (for [[name encoder expected] +encoders+
        [mode make-call] [["bytes" bytes-call]
                          ["output-stream" output-stream-call]]]
    {:title (str "ring: " name ": " mode)
     :call (make-call encoder)
     :expected expected}))

;; Runs every case once, so the benchmarks don't silently break again.
(deftest encoders-test
  (doseq [{:keys [call expected] :as c} (cases)]
    (testing (:title c)
      (is (= expected (call))))))

(defn encode-ring []
  (doseq [{:keys [call expected] :as c} (cases)]
    (title (:title c))
    (assert (= expected (call)))
    (cc/quick-bench (call))))

(comment
  (encode-ring))
