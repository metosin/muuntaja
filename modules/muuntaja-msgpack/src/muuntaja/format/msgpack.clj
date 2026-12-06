(ns muuntaja.format.msgpack
  "Uses [clojure-msgpack](https://github.com/edma2/clojure-msgpack)"
  (:refer-clojure :exclude [format])
  (:require [clojure.walk :as walk]
            [msgpack.core :as msgpack]
            [msgpack.clojure-extensions]
            [muuntaja.format.core :as core])
  (:import (java.io ByteArrayOutputStream DataInputStream DataOutputStream OutputStream)
           (java.nio ByteBuffer)
           (java.time Instant)
           (java.util Date)))

;;
;; Timestamp extension type (-1) from the MessagePack spec:
;; https://github.com/msgpack/msgpack/blob/master/spec.md#timestamp-extension-type
;;
;; clojure-msgpack has no support for it (its `extend-msgpack` only allows
;; application types 0-127), so `java.util.Date` and `java.time.Instant` are
;; encoded here using the smallest of the 32, 64 and 96-bit forms, and all
;; three forms are decoded into `java.util.Date` (like `#inst`).
;;

(def ^:private timestamp-type -1)

(defn- timestamp-ext [^long seconds ^long nanos]
  (msgpack/->Ext
    timestamp-type
    (if (zero? (unsigned-bit-shift-right seconds 34))
      (let [data64 (bit-or (bit-shift-left nanos 34) seconds)]
        (if (zero? (bit-and data64 (unchecked-long 0xffffffff00000000)))
          ;; timestamp 32: uint32 seconds
          (.array (.putInt (ByteBuffer/allocate 4) (unchecked-int data64)))
          ;; timestamp 64: uint30 nanoseconds, uint34 seconds
          (.array (.putLong (ByteBuffer/allocate 8) data64))))
      ;; timestamp 96: uint32 nanoseconds, int64 seconds
      (.array (-> (ByteBuffer/allocate 12)
                  (.putInt (unchecked-int nanos))
                  (.putLong seconds))))))

(extend-protocol msgpack/Packable
  Date
  (packable-pack [d s opts]
    (let [millis (.getTime d)]
      (msgpack/packable-pack
        (timestamp-ext (Math/floorDiv millis 1000)
                       (* (Math/floorMod millis 1000) 1000000))
        s opts)))

  Instant
  (packable-pack [i s opts]
    (msgpack/packable-pack (timestamp-ext (.getEpochSecond i) (.getNano i)) s opts)))

(defmethod msgpack/refine-ext timestamp-type [{:keys [^bytes data]}]
  (let [buf (ByteBuffer/wrap data)
        [seconds nanos] (case (alength data)
                          4 [(Integer/toUnsignedLong (.getInt buf)) 0]
                          8 (let [data64 (.getLong buf)]
                              [(bit-and data64 0x3ffffffff)
                               (unsigned-bit-shift-right data64 34)])
                          12 (let [nanos (Integer/toUnsignedLong (.getInt buf))]
                               [(.getLong buf) nanos])
                          (throw (IllegalArgumentException.
                                   (str "Invalid msgpack timestamp length: " (alength data)))))]
    (Date/from (Instant/ofEpochSecond seconds nanos))))

(defn decoder [{:keys [keywords?] :as options}]
  (let [transform (if keywords? walk/keywordize-keys identity)]
    (reify
      core/Decode
      (decode [_ data _]
        (transform (msgpack/unpack-stream (DataInputStream. data) options))))))

(defn encoder [options]
  (reify
    core/EncodeToBytes
    (encode-to-bytes [_ data _]
      (with-open [out-stream (ByteArrayOutputStream.)]
        (let [data-out (DataOutputStream. out-stream)]
          (msgpack/pack-stream (walk/stringify-keys data) data-out options))
        (.toByteArray out-stream)))
    core/EncodeToOutputStream
    (encode-to-output-stream [_ data _]
      (fn [^OutputStream output-stream]
        (let [data-out (DataOutputStream. output-stream)]
          (msgpack/pack-stream (walk/stringify-keys data) data-out options))))))

(def format
  (core/map->Format
    {:name "application/msgpack"
     :decoder [decoder {:keywords? true}]
     :encoder [encoder]}))
