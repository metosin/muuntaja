(ns muuntaja.format.edn
  (:refer-clojure :exclude [format])
  (:require [clojure.edn :as edn]
            [muuntaja.format.core :as core])
  (:import (java.io InputStreamReader PushbackReader InputStream OutputStream)))

(defn decoder
  "EDN decoder. `options` are passed to `clojure.edn/read`.

  Only the tagged literals built into `clojure.edn` (`#inst`, `#uuid`) are
  enabled by default. Data readers from the classpath (`*data-readers*`) are
  not: request bodies come from untrusted clients and some readers can run
  code. Enable the readers you need explicitly with `:readers`."
  [options]
  (let [options (or options {})]
    (reify
      core/Decode
      (decode [_ data charset]
        (edn/read options (PushbackReader. (InputStreamReader. ^InputStream data ^String charset)))))))

(defn encoder [_]
  (reify
    core/EncodeToBytes
    (encode-to-bytes [_ data charset]
      (.getBytes
       (let [w (new java.io.StringWriter)]
         (print-method data w)
         (.toString w))
       ^String charset))
    core/EncodeToOutputStream
    (encode-to-output-stream [_ data charset]
      (fn [^OutputStream output-stream]
        (.write output-stream (.getBytes
                                (pr-str data)
                                ^String charset))))))

(def format
  (core/map->Format
    {:name "application/edn"
     :decoder [decoder]
     :encoder [encoder]}))
