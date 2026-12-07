(ns muuntaja.core-test
  (:require [clojure.test :refer :all]
            [muuntaja.core :as m]
            [clojure.string :as str]
            [muuntaja.format.core :as core]
            [muuntaja.format.form :as form-format]
            [muuntaja.format.cheshire :as cheshire-format]
            [muuntaja.format.msgpack :as msgpack-format]
            [muuntaja.format.yaml :as yaml-format]
            [muuntaja.format.charred :as charred-format]
            [jsonista.core :as j]
            [clojure.java.io :as io]
            [muuntaja.protocols :as protocols]
            [muuntaja.util :as util])
  (:import (java.nio.charset Charset)
           (java.io FileInputStream)
           (java.nio.file Files)
           (com.fasterxml.jackson.core JsonFactory)
           (com.fasterxml.jackson.core.json JsonReadFeature)
           (com.fasterxml.jackson.databind DeserializationFeature)))

;;; Charset overriding doesn't work on newer JVMs
#_(defn set-jvm-default-charset! [charset]
  (System/setProperty "file.encoding" charset)
  (doto
    (.getDeclaredField Charset "defaultCharset")
    (.setAccessible true)
    (.set nil nil))
  nil)

#_(defmacro with-default-charset [charset & body]
  `(let [old-charset# (str (Charset/defaultCharset))]
     (try
       (set-jvm-default-charset! ~charset)
       ~@body
       (finally
         (set-jvm-default-charset! old-charset#)))))

(def m
  (m/create
    (-> m/default-options
        (m/install form-format/format)
        (m/install msgpack-format/format)
        (m/install yaml-format/format)
        (m/install cheshire-format/format "application/json+cheshire")
        (m/install charred-format/format "application/json+charred"))))

(deftest core-test
  (testing "muuntaja?"
    (is (m/muuntaja? m)))

  (testing "default encodes & decodes"
    (is (= #{"application/edn"
             "application/json"
             "application/transit+json"
             "application/transit+msgpack"}
           (m/encodes m/instance)
           (m/decodes m/instance))))

  (testing "custom encodes & decodes"
    (is (= #{"application/edn"
             "application/json"
             "application/json+cheshire"
             "application/json+charred"
             "application/msgpack"
             "application/transit+json"
             "application/transit+msgpack"
             "application/x-www-form-urlencoded"
             "application/x-yaml"}
           (m/encodes m)
           (m/decodes m))))

  (testing "encode & decode"
    (let [data {:kikka 42}]
      (testing "with default instance"
        (is (= "{\"kikka\":42}" (slurp (m/encode "application/json" data))))
        (is (= data (m/decode "application/json" (m/encode "application/json" data)))))
      (testing "with muuntaja instance"
        (is (= "{\"kikka\":42}" (slurp (m/encode m "application/json" data))))
        (is (= data (m/decode m "application/json" (m/encode m "application/json" data)))))))

  (testing "symmetic encode + decode for all formats"
    (let [data {:kikka 42, :childs {:facts [1.2 true {:so "nested"}]}}]
      (are [format]
        (= data (m/decode m format (m/encode m format data)))
        "application/json"
        "application/json+cheshire"
        "application/json+charred"
        "application/edn"
        "application/x-yaml"
        "application/msgpack"
        "application/transit+json"
        "application/transit+msgpack")))

  ;;; Charset overriding doesn't work on newer JVMs
 #_ (testing "charsets"
    (testing "default is UTF-8"
      (is (= "UTF-8" (str (Charset/defaultCharset)))))
    (testing "default can be changed"
      (with-default-charset
        "UTF-16"
        (is (= "UTF-16" (str (Charset/defaultCharset)))))))

  (testing "on empty input"
    (let [empty (fn [] (util/byte-stream (byte-array 0)))
          m2 (m/create
               (-> m/default-options
                   (m/install msgpack-format/format)
                   (m/install yaml-format/format)
                   (m/install cheshire-format/format "application/json+cheshire")
                   (m/install charred-format/format "application/json+charred")
                   (assoc :allow-empty-input? false)))]

      (testing "by default - nil is returned for empty stream"
        (is (nil? (m/decode m "application/transit+json" (empty)))))

      (testing "by default - nil input returns nil stream"
        (is (nil? (m/decode m "application/transit+json" nil))))

      (testing "optionally decoder can decide to throw"
        (is (thrown? Exception (m/decode m2 "application/transit+json" (empty))))
        (is (thrown? Exception (m/decode m2 "application/transit+json" nil))))

      (testing "all formats"
        (testing "with :allow-empty-input? false"

          (testing "cheshire json & yaml return nil"
            (are [format]
              (= nil (m/decode m2 format (empty)))
              "application/json+cheshire"
              "application/x-yaml"))

          (testing "others fail"
            (are [format]
              (thrown-with-msg? Exception #"Malformed" (m/decode m2 format (empty)))
              "application/edn"
              "application/json"
              "application/json+charred"
              "application/msgpack"
              "application/transit+json"
              "application/transit+msgpack")))

        (testing "with defaults"
          (testing "all formats return nil"
            (are [format]
              (= nil (m/decode m format (empty)))
              "application/json"
              "application/json+cheshire"
              "application/json+charred"
              "application/edn"
              "application/x-yaml"
              "application/msgpack"
              "application/transit+json"
              "application/transit+msgpack"))))))

  (testing "non-binary-formats encoding with charsets"
    (let [data {:fée "böz"}
          iso-encoded #(slurp (m/encode m % data "ISO-8859-1"))]
      (testing "application/json & application/edn use the given charset"
        (is (= "{\"f�e\":\"b�z\"}" (iso-encoded "application/json")))
        (is (= "{\"f�e\":\"b�z\"}" (iso-encoded "application/json+cheshire")))
        (is (= "{\"f�e\":\"b�z\"}" (iso-encoded "application/json+charred")))
        (is (= "{:f�e \"b�z\"}" (iso-encoded "application/edn"))))

      (testing "application/x-yaml & application/transit+json use the platform charset"
        (testing "utf-8"
          (is (= "{fée: böz}\n" (iso-encoded "application/x-yaml")))
          (is (= "[\"^ \",\"~:fée\",\"böz\"]" (iso-encoded "application/transit+json"))))
        ;;; Charset overriding does not work on newer JVMs
       #_ (testing "when default charset is ISO-8859-1"
          (with-default-charset
            "ISO-8859-1"
            (testing "application/x-yaml works"
              (is (= "{f�e: b�z}\n" (iso-encoded "application/x-yaml"))))
            (testing "application/transit IS BROKEN"
              (is (not= "[\"^ \",\"~:f�e\",\"b�z\"]" (iso-encoded "application/transit+json")))))))))

  (testing "all formats handle different charsets symmetrically"
    (let [data {:fée "böz"}
          encode-decode #(as-> data $
                               (m/encode m % $ "ISO-8859-1")
                               (m/decode m % $ "ISO-8859-1"))]
      (are [format]
        (= data (encode-decode format))
        "application/json"
        "application/json+cheshire"
        "application/json+charred"
        "application/edn"
        ;; platform charset
        "application/x-yaml"
        ;; binary
        "application/msgpack"
        ;; platform charset
        "application/transit+json"
        ;; binary
        "application/transit+msgpack")))

  (testing "encoder & decoder"
    (let [m (m/create)
          data {:kikka 42}
          json-encoder (m/encoder m "application/json")
          json-decoder (m/decoder m "application/json")]
      (is (= "{\"kikka\":42}" (slurp (json-encoder data))))
      (is (= data (-> data json-encoder json-decoder)))

      (testing "invalid encoder /decoder returns nil"
        (is (nil? (m/encoder m "application/INVALID")))
        (is (nil? (m/decoder m "application/INVALID"))))

      (testing "decode exception"
        (is (thrown?
              Exception
              (json-decoder "{:invalid :syntax}"))))))

  (testing "adding new format"
    (let [name "application/upper"
          upper-case-format {:name name
                             :decoder (reify
                                        core/Decode
                                        (decode [_ data _]
                                          (str/lower-case (slurp data))))
                             :encoder (reify
                                        core/EncodeToBytes
                                        (encode-to-bytes [_ data _]
                                          (.getBytes (str/upper-case data))))}
          m (m/create (m/install m/default-options upper-case-format))
          encode (m/encoder m name)
          decode (m/decoder m name)
          data "olipa kerran avaruus"]
      (is (= "OLIPA KERRAN AVARUUS" (slurp (encode data))))
      (is (= data (decode (encode data))))))

  (testing "invalid format fails fast"
    (let [upper-case-format {:name "application/upper"
                             :decoder (fn [_ data _]
                                        (str/lower-case (slurp data)))}]
      (is (thrown? Exception (m/create (m/install m/default-options upper-case-format))))))

  (testing "implementing wrong protocol fails fast"
    (let [upper-case-format {:name "application/upper"
                             :return :output-stream
                             :encoder (reify
                                        core/EncodeToBytes
                                        (encode-to-bytes [_ data _]
                                          (.getBytes (str/upper-case data))))}]
      (is (thrown? Exception (m/create (m/install m/default-options upper-case-format))))))

  (testing "setting non-existing format as default throws exception"
    (is (thrown?
          Exception
          (m/create
            (-> m/default-options
                (assoc :default-format "kikka"))))))

  (testing "selecting non-existing format as default throws exception"
    (is (thrown?
          Exception
          (m/create
            (-> m/default-options
                (m/select-formats ["kikka"]))))))

  (testing "overriding adapter options"
    (let [decode-json-kw (m/decoder
                           (m/create)
                           "application/json")
          decode-json (m/decoder
                        (m/create
                          (assoc-in
                            m/default-options
                            [:formats "application/json" :decoder-opts]
                            {:decode-key-fn false}))
                        "application/json")
          decode-json2 (m/decoder
                         (m/create
                           (assoc-in
                             m/default-options
                             [:formats "application/json" :opts]
                             {:decode-key-fn false}))
                         "application/json")
          decode-json3 (m/decoder
                         (m/create
                           (assoc-in
                             m/default-options
                             [:formats "application/json" :opts]
                             {:mapper (j/object-mapper {:decode-key-fn false})}))
                         "application/json")]
      (is (= {:kikka true} (decode-json-kw "{\"kikka\":true}")))
      (is (= {"kikka" true} (decode-json "{\"kikka\":true}")))
      (is (= {"kikka" true} (decode-json2 "{\"kikka\":true}")))
      (is (= {"kikka" true} (decode-json3 "{\"kikka\":true}")))))

  (testing "overriding invalid adapter options fails"
    (is (thrown?
          Exception
          (m/create
            (-> m/default-options
                (assoc-in
                  [:formats "application/jsonz" :encoder-opts]
                  {:keywords? false})))))
    (is (thrown?
          Exception
          (m/create
            (-> m/default-options
                (assoc-in
                  [:formats "application/jsonz" :decoder-opts]
                  {:keywords? false}))))))

  (testing "decode response body for all formats"
    (let [m (m/create
             (-> m/default-options
                 (assoc :return :output-stream)
                 (m/install form-format/format)
                 (m/install msgpack-format/format)
                 (m/install yaml-format/format)
                 (m/install cheshire-format/format "application/json+cheshire")))
          dataset [{:kikka 42, :childs {:facts [1.2 true {:so "nested"}]}}
                   nil
                   false]]
      (doseq [data dataset]
        (are [format]
            (= data (m/decode-response-body m {:body (m/encode m format data) :headers {"Content-Type" format}}))
          "application/json"
          "application/json+cheshire"
          "application/edn"
          "application/x-yaml"
          "application/msgpack"
          "application/transit+json"
          "application/transit+msgpack")))))

(deftest request-charset-negotiation-test
  (let [m (m/create)
        negotiate (fn [content-type]
                    (-> (m/negotiate-request-response m {:headers {"content-type" content-type}})
                        (m/get-request-format-and-charset)
                        (select-keys [:format :charset])))]
    (are [content-type expected]
      (= expected (negotiate content-type))

      ;; charset before and after other parameters
      "application/json; charset=ISO-8859-1; boundary=x"
      {:format "application/json", :charset "iso-8859-1"}

      "application/json; boundary=x; charset=ISO-8859-1"
      {:format "application/json", :charset "iso-8859-1"}

      ;; quoted charset
      "application/json; charset=\"UTF-16\""
      {:format "application/json", :charset "utf-16"}

      ;; empty charset falls back to the default
      "application/json; charset="
      {:format "application/json", :charset "utf-8"}

      ;; content-type not handled by muuntaja
      "multipart/form-data; charset=ISO-8859-1; boundary=x"
      {:format nil, :charset "iso-8859-1"})

    (testing "unknown charset still fails"
      (is (thrown-with-msg?
            Exception #"Can't negotiate on request charset"
            (negotiate "application/json; boundary=x; charset=kikka"))))))

(deftest form-data
  (testing "basic form encoding"
    (let [data {:kikka 42, :childs ['not "so" "nested"]}
          format "application/x-www-form-urlencoded"]
      (is (= "kikka=42&childs=not&childs=so&childs=nested"
             (slurp (m/encode m format data))))))

  (testing "basic form encoding with string keywords"
    (let [data {"kikka" 42, "childs" ['not "so" "nested"]}
          format "application/x-www-form-urlencoded"]
      (is (= "kikka=42&childs=not&childs=so&childs=nested"
             (slurp (m/encode m format data))))))

  (testing "basic form decoding"
    (let [data "kikka=42&childs=not&childs=so&childs=nested=but+messed+up"
          format "application/x-www-form-urlencoded"]
      (is (= {:kikka "42", :childs ["not" "so" "nested=but messed up"]}
             (m/decode m format data)))))

  (testing "form decoding with different decode-key-fn"
    (let [data "kikka=42&childs=not&childs=so&childs=nested=but+messed+up"
          format "application/x-www-form-urlencoded"]
      (is (= {"kikka" "42", "childs" ["not" "so" "nested=but messed up"]}
             (-> (m/options m)
                 (assoc-in [:formats "application/x-www-form-urlencoded" :decoder-opts :decode-key-fn] identity)
                 (m/create)
                 (m/decode format data)))))))

(deftest cheshire-json-options
  (testing "pre 0.6.0 options fail at creation time"
    (testing ":bigdecimals?"
      (is (thrown-with-msg?
            AssertionError
            #"default JSON formatter has changed"
            (m/create
              (-> m/default-options
                  (assoc-in
                    [:formats "application/json" :decoder-opts]
                    {:bigdecimals? false}))))))
    (testing ":key-fn"
      (is (thrown-with-msg?
            Error
            #"default JSON formatter has changed"
            (m/create
              (-> m/default-options
                  (assoc-in
                    [:formats "application/json" :decoder-opts]
                    {:key-fn false}))))))))

;; https://github.com/metosin/muuntaja/issues/95
(deftest json-jackson-features
  (let [json "{\"kikka\":\"a\tb\"}"]
    (testing "raw control chars in strings fail by default"
      (is (thrown? Exception (m/decode (m/create) "application/json" json))))

    (testing "parser features via :factory, other options still applied"
      (let [factory (-> (JsonFactory/builder)
                        (.enable JsonReadFeature/ALLOW_UNESCAPED_CONTROL_CHARS)
                        (.build))
            m (m/create
                (assoc-in
                  m/default-options
                  [:formats "application/json" :decoder-opts]
                  {:factory factory}))]
        (is (= {:kikka "a\tb"} (m/decode m "application/json" json)))))

    (testing "mapper features via :mapper"
      (let [m (m/create
                (assoc-in
                  m/default-options
                  [:formats "application/json" :decoder-opts]
                  {:mapper (doto (j/object-mapper {:decode-key-fn true})
                             (.enable DeserializationFeature/FAIL_ON_TRAILING_TOKENS))}))]
        (is (= {:kikka 1} (m/decode m "application/json" "{\"kikka\":1}")))
        (is (thrown? Exception (m/decode m "application/json" "{\"kikka\":1} 2")))))))

(deftest msgpack-encoder-options
  ;; 40 chars: str8 (0xd9) by default, raw16 (0xda) in compatibility mode
  (let [data {:kikka (apply str (repeat 40 "x"))}
        encode (fn [return opts]
                 (let [m (m/create
                           (-> m/default-options
                               (assoc :return return)
                               (m/install msgpack-format/format)
                               (assoc-in [:formats "application/msgpack" :encoder-opts] opts)))]
                   (with-open [in (protocols/into-input-stream
                                    (m/encode m "application/msgpack" data))]
                     (.readAllBytes in))))
        ;; fixmap(1), fixstr "kikka" (6 bytes), then the value's header
        str-header (fn [^bytes bs] (bit-and 0xff (aget bs 7)))]
    (doseq [return [:input-stream :bytes :output-stream]]
      (testing (str "with :return " return)
        (testing "default"
          (is (= 0xd9 (str-header (encode return nil)))))
        (testing ":compatibility-mode is passed to clojure-msgpack"
          (is (= 0xda (str-header (encode return {:compatibility-mode true})))))))))

(deftest edn-readers-test
  ;; Stand-in for a tagged literal reader that some dependency on the
  ;; classpath registers via data_readers.clj (e.g. Datomic's #db/fn).
  (binding [*data-readers* (assoc *data-readers* 'muuntaja.test/inc inc)]
    (testing "data readers from the classpath are not enabled by default"
      (let [e (try
                (m/decode (m/create) "application/edn" "{:value #muuntaja.test/inc 41}")
                nil
                (catch Exception e e))]
        (is (= :muuntaja/decode (:type (ex-data e))))
        (is (re-find #"No reader function for tag muuntaja.test/inc"
                     (str (ex-message (ex-cause e)))))))

    (testing "clojure.edn built-in tagged literals still work"
      (is (= {:inst #inst "2020-01-01" :uuid #uuid "f81d4fae-7dec-11d0-a765-00a0c91e6bf6"}
             (m/decode (m/create) "application/edn"
                       "{:inst #inst \"2020-01-01\" :uuid #uuid \"f81d4fae-7dec-11d0-a765-00a0c91e6bf6\"}"))))

    (testing "readers can be enabled explicitly"
      (is (= {:value 42}
             (m/decode
               (m/create
                 (assoc-in m/default-options
                           [:formats "application/edn" :decoder-opts]
                           {:readers {'muuntaja.test/inc inc}}))
               "application/edn" "{:value #muuntaja.test/inc 41}")))
      (is (= {:value 42}
             (m/decode
               (m/create
                 (assoc-in m/default-options
                           [:formats "application/edn" :decoder-opts]
                           {:readers *data-readers*}))
               "application/edn" "{:value #muuntaja.test/inc 41}"))))))

(deftest slurp-test
  (let [file (io/file "dev-resources/json10b.json")
        expected (slurp file)]
    (testing "bytes"
      (is (= expected (m/slurp (Files/readAllBytes (.toPath file))))))
    (testing "File"
      (is (= expected (m/slurp file))))
    (testing "InputStream"
      (is (= expected (m/slurp (FileInputStream. file)))))
    (testing "StreamableResponse"
      (is (= expected (m/slurp (protocols/->StreamableResponse (partial io/copy file))))))
    (testing "String"
      (is (= expected (m/slurp expected))))
    (testing "nil"
      (is (= nil (m/slurp nil))))))

(deftest encode-to-byte-stream-test
  (testing "symmetic encode + decode for all formats"
    (let [m (m/create
              (-> m/default-options
                  (assoc :return :output-stream)
                  (m/install form-format/format)
                  (m/install msgpack-format/format)
                  (m/install yaml-format/format)
                  (m/install cheshire-format/format "application/json+cheshire")
                  (m/install charred-format/format "application/json+charred")))]
      (let [data {:kikka 42, :childs {:facts [1.2 true {:so "nested"}]}}]
        (are [format]
          (= data (m/decode m format (m/encode m format data)))
          "application/json"
          "application/json+cheshire"
          "application/json+charred"
          "application/edn"
          "application/x-yaml"
          "application/msgpack"
          "application/transit+json"
          "application/transit+msgpack")))))

(deftest content-type-header-case-test
  (let [request (m/negotiate-request-response m {:headers {"accept" "application/json"}})
        encode (fn [response] (m/format-response m request response))]

    (testing "response with a Content-Type header is not encoded, regardless of the header name case, #99"
      (doseq [header ["Content-Type" "content-type" "CONTENT-TYPE"]]
        (testing header
          (let [response {:status 200, :headers {"X-Kikka" "kukka", header "text/plain", "X-Kukka" "kikka"}, :body {:kikka 42}}]
            (is (= response (encode response)))))))

    (testing "response without a Content-Type header is encoded"
      (let [response (encode {:status 200, :headers {"X-Kikka" "kukka"}, :body {:kikka 42}})]
        (is (= "application/json; charset=utf-8" (get-in response [:headers "Content-Type"])))
        (is (= "{\"kikka\":42}" (slurp (:body response))))))

    (testing "a Content-Type header with a nil value counts as missing, so the response is encoded"
      (let [response (encode {:status 200, :headers {"Content-Type" nil}, :body {:kikka 42}})]
        (is (= "application/json; charset=utf-8" (get-in response [:headers "Content-Type"])))
        (is (= "{\"kikka\":42}" (slurp (:body response))))))

    (testing "with :muuntaja/encode, an existing Content-Type header is kept, regardless of the header name case"
      (doseq [header ["Content-Type" "content-type"]]
        (testing header
          (let [response (encode {:status 200
                                  :muuntaja/encode true
                                  :headers {header "application/vnd.kikka+json"}
                                  :body {:kikka 42}})]
            (is (= {header "application/vnd.kikka+json"} (:headers response)))
            (is (= "{\"kikka\":42}" (slurp (:body response))))))))

    (testing "decode-response-body reads the Content-Type header regardless of the header name case"
      (doseq [header ["Content-Type" "content-type" "CONTENT-TYPE"]]
        (testing header
          (is (= {:kikka 42}
                 (m/decode-response-body m {:headers {header "application/json"}
                                            :body (m/encode m "application/json" {:kikka 42})}))))))

    (testing "decode failure reports the Content-Type header regardless of the header name case"
      (is (thrown-with-msg?
            Exception
            #"Unknown response Content-Type: application/kikka"
            (m/decode-response-body m {:headers {"content-type" "application/kikka"}
                                       :body "kikka"}))))))

(deftest decode-response-body-without-content-type-test
  (testing "nil or empty body without a Content-Type decodes to nil, #101"
    (doseq [headers [nil {} {"X-Kikka" "kukka"} {"Content-Type" nil}]
            body [nil "" (byte-array 0) (io/input-stream (byte-array 0))]]
      (testing (pr-str headers body)
        (is (nil? (m/decode-response-body m {:status 204, :headers headers, :body body}))))))

  (testing "a body without a Content-Type still throws"
    (doseq [body ["{\"kikka\":42}"
                  (.getBytes "{\"kikka\":42}" "utf-8")
                  (io/input-stream (.getBytes "{\"kikka\":42}" "utf-8"))]]
      (testing (type body)
        (let [e (try
                  (m/decode-response-body m {:status 200, :headers {}, :body body})
                  nil
                  (catch Exception e e))]
          (is (= "No Content-Type found" (ex-message e)))
          (is (= :muuntaja/decode (:type (ex-data e))))
          (testing "the body in the error still has all its content"
            (is (= "{\"kikka\":42}" (m/slurp (-> e ex-data :response :body)))))))))

  (testing "a body stream that supports mark/reset is left at its start"
    (let [body (io/input-stream (.getBytes "{\"kikka\":42}" "utf-8"))]
      (is (.markSupported body))
      (is (thrown? Exception (m/decode-response-body m {:headers {}, :body body})))
      (is (= "{\"kikka\":42}" (m/slurp body)))))

  (testing "a body stream without mark/reset still has all its content in the error"
    (let [body (proxy [java.io.FilterInputStream] [(io/input-stream (.getBytes "{\"kikka\":42}" "utf-8"))]
                 (markSupported [] false))
          e (try
              (m/decode-response-body m {:headers {}, :body body})
              nil
              (catch Exception e e))]
      (is (not (.markSupported body)))
      (is (= "{\"kikka\":42}" (m/slurp (-> e ex-data :response :body))))))
  (testing "an empty body stream without mark/reset decodes to nil"
    (let [body (proxy [java.io.FilterInputStream] [(io/input-stream (byte-array 0))]
                 (markSupported [] false))]
      (is (nil? (m/decode-response-body m {:headers {}, :body body}))))))

(deftest format-client-request-test
  (let [m (m/create)
        accept "application/json, application/edn;q=0.9, application/transit+json;q=0.9, application/transit+msgpack;q=0.9"]

    (testing "encodes the body with the default format and sets content-type and accept, #101"
      (let [request (m/format-client-request m {:method :post, :url "http://localhost", :body {:kikka 42}})]
        (is (= {:method :post
                :url "http://localhost"
                :headers {"content-type" "application/json; charset=utf-8"
                          "accept" accept}}
               (dissoc request :body)))
        (is (bytes? (:body request)))
        (is (= "{\"kikka\":42}" (m/slurp (:body request))))))

    (testing "the default instance"
      (is (= "{\"kikka\":42}" (m/slurp (:body (m/format-client-request {:body {:kikka 42}}))))))

    (testing "encodes the body with the given format"
      (let [request (m/format-client-request m {:body {:kikka 42}} "application/edn")]
        (is (= "application/edn; charset=utf-8" (get-in request [:headers "content-type"])))
        (is (= "{:kikka 42}" (m/slurp (:body request))))))

    (testing "round-trips via decode-response-body for all formats"
      (doseq [format ["application/json" "application/edn" "application/transit+json" "application/transit+msgpack"]
              data [{:kikka 42} [1 2 3] "kikka" false]]
        (testing (pr-str format data)
          (let [{:keys [headers body]} (m/format-client-request m {:body data} format)]
            (is (= data (m/decode-response-body m {:headers {"Content-Type" (get headers "content-type")}
                                                   :body body})))))))

    (testing "nil body is not encoded and gets no content-type"
      (is (= {:method :get, :headers {"accept" accept}}
             (m/format-client-request m {:method :get})))
      (is (= {:body nil, :headers {"accept" accept}}
             (m/format-client-request m {:body nil}))))

    (testing "a Content-Type header in any case is replaced"
      (doseq [header ["Content-Type" "content-type" "CONTENT-TYPE"]]
        (testing header
          (is (= {"content-type" "application/json; charset=utf-8"
                  "accept" accept
                  "X-Kikka" "kukka"}
                 (:headers (m/format-client-request m {:headers {header "text/plain", "X-Kikka" "kukka"}
                                                       :body {:kikka 42}})))))))

    (testing "an Accept header in any case is kept"
      (doseq [header ["Accept" "accept"]]
        (testing header
          (is (= {header "application/edn"
                  "content-type" "application/json; charset=utf-8"}
                 (:headers (m/format-client-request m {:headers {header "application/edn"}
                                                       :body {:kikka 42}})))))))

    (testing "the body is a byte array with any :return"
      (doseq [return [:input-stream :bytes :output-stream]]
        (testing return
          (let [m (m/create (assoc m/default-options :return return))
                body (:body (m/format-client-request m {:body {:kikka 42}}))]
            (is (bytes? body))
            (is (= "{\"kikka\":42}" (String. ^bytes body "utf-8")))))))

    (testing "accept lists the decodable formats, the default format first"
      (is (= "application/edn, application/json;q=0.9"
             (get-in (m/format-client-request
                       (m/create (-> m/default-options
                                     (m/select-formats ["application/json" "application/edn"])
                                     (assoc :default-format "application/edn")))
                       {})
                     [:headers "accept"]))))

    (testing "no accept header if the instance decodes nothing"
      (let [m (m/create (-> m/default-options
                            (m/select-formats ["application/json"])
                            (update-in [:formats "application/json"] dissoc :decoder)))]
        (is (= {"content-type" "application/json; charset=utf-8"}
               (:headers (m/format-client-request m {:body {:kikka 42}}))))))

    (testing "the encoder is needed only for a body"
      (is (= {:headers {"accept" accept}}
             (m/format-client-request m {} "application/kikka"))))

    (testing "unknown format throws"
      (is (thrown-with-msg?
            Exception
            #"encoder not found for \"application/kikka\""
            (m/format-client-request m {:body {:kikka 42}} "application/kikka"))))))
