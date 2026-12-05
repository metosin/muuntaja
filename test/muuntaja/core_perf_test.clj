(ns muuntaja.core-perf-test
  (:require [clojure.test :refer [deftest is testing]]
            [criterium.core :as cc]
            [muuntaja.core :as m]
            [muuntaja.middleware :as middleware]
            [muuntaja.interceptor :as interceptor]
            [muuntaja.test_utils :refer :all]
            [cheshire.core :as cheshire]
            [ring.middleware.format-params]
            [ring.middleware.format]
            [ring.middleware.transit]
            [ring.middleware.json]
            [io.pedestal.http]
            [io.pedestal.http.body-params]
            [io.pedestal.http.content-negotiation]
            [muuntaja.format.cheshire :as cheshire-format]
            [muuntaja.format.core :as format-core]
            [ring.core.protocols :as protocols]
            [clojure.java.io :as io]
            [clojure.pprint])
  (:import (java.io InputStreamReader ByteArrayOutputStream ByteArrayInputStream File)))

(set! *warn-on-reflection* true)

;;
;; start repl with `lein perf repl`
;;

(defn json-request [data]
  {:headers {"content-type" "application/json"
             "accept" "application/json"}
   :body (cheshire/generate-string data)})

(def +json-request+ (json-request {:kikka 42}))

(defn transit-request [data]
  {:headers {"content-type" "application/transit+json"
             "accept" "application/transit+json"}
   :body (slurp (m/encode m/instance "application/transit+json" data))})

(def +transit-json-request+
  {:headers {"content-type" "application/transit+json; charset=utf-8"
             "accept" "application/transit+json"
             "accept-charset" "utf-8"}
   :body "[\"^ \",\"~:kikka\",42]"})

(defn- to-byte-stream [^String x ^String charset]
  (ByteArrayInputStream. (.getBytes x charset)))

(defrecord Hello [^String name])

(def +handler+ (fn [request] {:status 200 :body (:body-params request)}))
(def +handler2+ (fn [_] {:status 200 :body (->Hello "yello")}))

(defn handle [context handler]
  (assoc context :response (handler (:request context))))

(defn ring-stream! [response]
  (let [os (ByteArrayOutputStream. 16384)]
    (protocols/write-body-to-stream (:body response) response os)
    os))

(defn fn-stream! [response]
  (let [os (ByteArrayOutputStream. 16384)]
    ((:body response) os)
    os))

;;
;; content-type matching
;;

(defn content-type-matching []

  (let [match? (fn [regexp]
                 (fn [{:keys [body] :as req}]
                   (if-let [^String type (get req :content-type
                                              (get-in req [:headers "Content-Type"]
                                                      (get-in req [:headers "content-type"])))]
                     (and body (not (empty? (re-find regexp type)))))))
        api-request? (some-fn
                       (match? #"^application/(vnd.+)?json")
                       (match? #"^application/(vnd.+)?(x-)?(clojure|edn)")
                       (match? #"^application/(vnd.+)?(x-)?msgpack")
                       (match? #"^(application|text)/(vnd.+)?(x-)?yaml")
                       (match? #"^application/(vnd.+)?(x-)?transit\+json")
                       (match? #"^application/(vnd.+)?(x-)?transit\+msgpack"))]

    (title "regex match (r-m-f style): JSON")
    (assert (api-request? +json-request+))
    (cc/quick-bench
      (api-request? +json-request+))

    (title "regex match (r-m-f style): TRANSIT")
    (assert (api-request? +transit-json-request+))
    (cc/quick-bench
      (api-request? +transit-json-request+)))

  (let [match? (fn [type]
                 (fn [req] (and (= (get-in req [:headers "content-type"]) type)
                                (:body req)
                                true)))
        api-request? (some-fn
                       (match? "application/json")
                       (match? "application/edn")
                       (match? "application/msgpack")
                       (match? "application/yaml")
                       (match? "application/transit+json; charset=utf-8")
                       (match? "application/transit+msgpack"))]

    (title "exact match: JSON")
    (assert (api-request? +json-request+))
    (cc/quick-bench
      (api-request? +json-request+))

    (title "exact match: TRANSIT")
    (assert (api-request? +transit-json-request+))
    (cc/quick-bench
      (api-request? +transit-json-request+))))

;;
;; Real
;;

(defn content-type []
  (let [m (m/create m/default-options)]

    (title "Content-type: JSON")
    (assert (= (m/->FormatAndCharset "application/json" "utf-8" "application/json")
               (m/request-format m +json-request+)))
    (cc/quick-bench (m/response-format m +json-request+))

    (title "Content-type: TRANSIT")
    (assert (= (m/->FormatAndCharset "application/transit+json" "utf-8" "application/transit+json")
               (m/request-format m +transit-json-request+)))
    (cc/quick-bench (m/response-format m +transit-json-request+))))

(defn accept []
  (let [m (m/create m/default-options)]

    (title "Accept: TRANSIT")
    (assert (= (m/->FormatAndCharset "application/transit+json" "utf-8" "application/transit+json")
               (m/response-format m +transit-json-request+)))
    (cc/quick-bench (m/response-format m +transit-json-request+))))

(set! *warn-on-reflection* true)

(defn negotiate-request []
  (let [m (-> m/default-options
              (assoc :decode-request-body? false)
              (m/create))]

    (title "Negotiate Request: JSON")
    (cc/quick-bench
      (m/negotiate-and-format-request m +json-request+))

    (title "Negotiate Request: Transit")
    (cc/quick-bench
      (m/negotiate-and-format-request m +transit-json-request+))))

(defn identity-encode-decode []
  ;; no-op coders: measures negotiation & formatting without parsing or serializing
  (let [body (.getBytes ^String (:body +json-request+) "utf-8")
        m (-> m/default-options
              (assoc-in [:formats "application/json" :decoder]
                        (reify format-core/Decode
                          (decode [_ _ _] {:kikka 42})))
              (assoc-in [:formats "application/json" :encoder]
                        (reify format-core/EncodeToBytes
                          (encode-to-bytes [_ _ _] body)))
              (m/create))]

    (title "naive - JSON identity")
    (let [wrap (fn [request]
                 (-> request
                     (assoc :body-params (-> request :body identity identity))
                     (assoc :body nil)))]
      (cc/quick-bench
        (wrap +json-request+)))

    (title "request-format - JSON identity")
    (assert (= {:kikka 42} (:body-params (m/negotiate-and-format-request m +json-request+))))
    (cc/quick-bench
      (m/negotiate-and-format-request m +json-request+))

    (title "requset-format & response-format - JSON identity")
    (let [wrap (fn [request]
                 (let [req (m/negotiate-and-format-request m request)]
                   (->> (+handler+ req) (m/format-response m req))))]
      (assert (= (:body +json-request+) (slurp (:body (wrap +json-request+)))))
      (cc/quick-bench
        (wrap +json-request+)))))

(defn parse-json []

  (title "muuntaja: parse-json-stream")
  (let [parse (m/decoder (m/create m/default-options) "application/json")
        request! (request-stream +json-request+)]
    (assert (= {:kikka 42} (parse (:body (request!)))))
    (cc/quick-bench (parse (:body (request!)))))

  (title "cheshire: parse-json-stream")
  (let [parse #(cheshire/parse-stream (InputStreamReader. %) true)
        request! (request-stream +json-request+)]
    (assert (= {:kikka 42} (parse (:body (request!)))))
    (cc/quick-bench (parse (:body (request!)))))

  (title "cheshire: parse-json-string")
  (let [parse #(cheshire/parse-string % true)
        request! (request-stream +json-request+)]
    (assert (= {:kikka 42} (parse (slurp (:body (request!))))))
    (cc/quick-bench (parse (slurp (:body (request!)))))))

(defn ring-middleware-format-e2e []

  (let [app (ring.middleware.format-params/wrap-restful-params +handler+ {:formats [:json-kw :edn :msgpack-kw :yaml-kw :transit-msgpack :transit-json]})
        request! (request-stream +json-request+)]

    (title "ring-middleware-format: JSON-REQUEST")
    (assert (= {:kikka 42} (:body (app (request!)))))
    (cc/quick-bench (app (request!))))

  (let [app (ring.middleware.format-params/wrap-restful-params +handler+ {:formats [:json-kw :edn :msgpack-kw :yaml-kw :transit-msgpack :transit-json]})
        request! (request-stream +transit-json-request+)]

    (title "ring-middleware-format: TRANSIT-REQUEST")
    (assert (= {:kikka 42} (:body (app (request!)))))
    (cc/quick-bench (app (request!))))

  (let [app (ring.middleware.format/wrap-restful-format +handler+ {:charset "utf-8" :formats [:json-kw :edn :msgpack-kw :yaml-kw :transit-msgpack :transit-json]})
        request! (request-stream +json-request+)]

    (title "ring-middleware-format: JSON-REQUEST-RESPONSE - fixed charset")
    (assert (= (:body +json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!)))))

  (let [app (ring.middleware.format/wrap-restful-format +handler+ {:formats [:json-kw :edn :msgpack-kw :yaml-kw :transit-msgpack :transit-json]})
        request! (request-stream +json-request+)]

    (title "ring-middleware-format: JSON-REQUEST-RESPONSE")
    (assert (= (:body +json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!)))))

  (let [app (ring.middleware.format/wrap-restful-format +handler+ {:charset "utf-8" :formats [:json-kw :edn :msgpack-kw :yaml-kw :transit-msgpack :transit-json]})
        request! (request-stream +transit-json-request+)]

    (title "ring-middleware-format: TRANSIT-REQUEST-RESPONSE - fixed charset")
    (assert (= (:body +transit-json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!)))))

  (let [app (ring.middleware.format/wrap-restful-format +handler+ {:formats [:json-kw :edn :msgpack-kw :yaml-kw :transit-msgpack :transit-json]})
        request! (request-stream +transit-json-request+)]

    (title "ring-middleware-format: TRANSIT-REQUEST-RESPONSE")
    (assert (= (:body +transit-json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!))))))

(defn ring-json-e2e []
  (let [+handler+ (fn [request] {:status 200 :body (:body request)})]

    (let [app (ring.middleware.json/wrap-json-body +handler+ {:keywords? true})
          request! (request-stream +json-request+)]

      (title "ring-json: JSON-REQUEST")
      (assert (= {:kikka 42} (:body (app (request!)))))
      (cc/quick-bench (app (request!))))

    (let [app (-> +handler+
                  (ring.middleware.json/wrap-json-body {:keywords? true})
                  (ring.middleware.json/wrap-json-response))
          request! (request-stream +json-request+)]

      (title "ring-json: JSON-REQUEST-RESPONSE")
      (assert (= (:body +json-request+) (str (ring-stream! (app (request!))))))
      (cc/quick-bench (app (request!)))
      (cc/quick-bench (ring-stream! (app (request!)))))))

(defn muuntaja-e2e []

  (let [app (middleware/wrap-format +handler+ (m/transform-formats
                                                m/default-options
                                                #(dissoc %2 :encoder :encode-protocol)))
        request! (request-stream +json-request+)]

    (title "muuntaja: JSON-REQUEST")
    (assert (= {:kikka 42} (:body (app (request!)))))
    (cc/quick-bench (app (request!))))

  (let [app (middleware/wrap-format +handler+ (m/transform-formats
                                                m/default-options
                                                #(dissoc %2 :encoder)))
        request! (request-stream +transit-json-request+)]

    (title "muuntaja: TRANSIT-REQUEST")
    (assert (= {:kikka 42} (:body (app (request!)))))
    (cc/quick-bench (app (request!))))

  (let [app (middleware/wrap-format +handler+ m/default-options)
        request! (request-stream +json-request+)]

    (title "muuntaja: JSON-REQUEST-RESPONSE")
    (assert (= (:body +json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!)))))

  (let [app (middleware/wrap-format +handler+ m/default-options)
        request! (request-stream +transit-json-request+)]

    (title "muuntaja: TRANSIT-REQUEST-RESPONSE")
    (assert (= (:body +transit-json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!))))))

(defn pedestal-interceptor-e2e []
  (let [negotiate-content (:enter (io.pedestal.http.content-negotiation/negotiate-content ["application/json" "application/edn" "application/transit+json"]))
        body-params (:enter (io.pedestal.http.body-params/body-params))
        json-body (:leave io.pedestal.http/json-body)
        transit-body (:leave io.pedestal.http/transit-body)]

    (let [handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :json-params)}))
          app (fn [ctx] (-> ctx negotiate-content body-params handler json-body :response))
          request! (context-stream (assoc +json-request+ :content-type "application/json"))]

      (title "pedestal: Interceptor JSON-REQUEST-RESPONSE (negotiate-content)")
      (assert (= (:body +json-request+) (str (fn-stream! (app (request!))))))
      (cc/quick-bench (app (request!)))
      (cc/quick-bench (fn-stream! (app (request!)))))

    (let [handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :json-params)}))
          app (fn [ctx] (-> ctx body-params handler json-body :response))
          request! (context-stream (assoc +json-request+ :content-type "application/json"))]

      (title "pedestal: Interceptor JSON-REQUEST-RESPONSE")
      (assert (= (:body +json-request+) (str (fn-stream! (app (request!))))))
      (cc/quick-bench (app (request!)))
      (cc/quick-bench (fn-stream! (app (request!)))))

    (let [handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :transit-params)}))
          app (fn [ctx] (-> ctx negotiate-content body-params handler transit-body :response))
          request! (context-stream (assoc +transit-json-request+ :content-type "application/transit+json"))]

      (title "pedestal: Interceptor TRANSIT-REQUEST-RESPONSE (negotiate-content)")
      (assert (= (:body +transit-json-request+) (str (fn-stream! (app (request!))))))
      (cc/quick-bench (app (request!)))
      (cc/quick-bench (fn-stream! (app (request!)))))

    (let [handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :transit-params)}))
          app (fn [ctx] (-> ctx body-params handler transit-body :response))
          request! (context-stream (assoc +transit-json-request+ :content-type "application/transit+json"))]

      (title "pedestal: Interceptor TRANSIT-REQUEST-RESPONSE")
      (assert (= (:body +transit-json-request+) (str (fn-stream! (app (request!))))))
      (cc/quick-bench (app (request!)))
      (cc/quick-bench (fn-stream! (app (request!)))))))

(defn interceptor-e2e []

  (let [{:keys [enter leave]} (interceptor/format-interceptor
                                (assoc m/default-options :return :output-stream))
        app (fn [ctx] (-> ctx enter (handle +handler+) leave :response))
        request! (context-stream +json-request+)]

    (title "muuntaja: Interceptor JSON-REQUEST-RESPONSE")
    (assert (= (:body +json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!)))))

  (let [{:keys [enter leave]} (interceptor/format-interceptor
                                (assoc m/default-options :return :output-stream))
        app (fn [ctx] (-> ctx enter (handle +handler+) leave :response))
        request! (context-stream +transit-json-request+)]

    (title "muuntaja: Interceptor TRANSIT-REQUEST-RESPONSE")
    (assert (= (:body +transit-json-request+) (str (ring-stream! (app (request!))))))
    (cc/quick-bench (app (request!)))
    (cc/quick-bench (ring-stream! (app (request!))))))

;;
;; PERF
;;

(def ^:dynamic *results-dir* "perf")

(defn next-number [dir]
  (as-> (io/file dir) $
        (.listFiles $)
        (map #(.getName ^File %) $)
        (keep (fn [s]
                (Long/parseLong (re-find #"\d+" s))) $)
        (apply max (or (seq $) [0]))
        (inc $)))

(defn mean [result]
  (if (seq result)
    (-> result :mean first (* 1000000000) long)))

(defn save-results! [file results]
  (io/make-parents file)
  (spit file (with-out-str (clojure.pprint/pprint results)))
  results)

(defn polished [result]
  (cond-> (dissoc result :results)
          (:outliers result) (update :outliers (partial into {}))))

(defmacro bench [& body]
  `(let [{[lower#] :lower-q :as result#} (cc/quick-benchmark ~@body {})]
     (println "\u001B[32m\n" (format "%.2fµs" (* 1000000 lower#)) "\u001B[0m")
     (println)
     (cc/report-result result#)
     (println)
     result#))

(defmacro report-bench [acc type size tool & body]
  `(do
     (title (str ~type " (" ~size ") - " ~tool))
     (swap! ~acc assoc-in [~type ~size ~tool] (polished (bench ~@body)))))

;; file sizes about about the size. good enough.
(defn e2e-json-comparison-different-payloads []
  (let [results (atom {})]
    (doseq [size ["10b" "100b" "1k" "10k" "100k"]
            :let [file (str "dev-resources/json" size ".json")
                  data (cheshire/parse-string (slurp file))
                  request (json-request data)
                  request! (request-stream request)]]

      (title file)

      (let [app (-> +handler+ (ring.middleware.format/wrap-restful-format))]
        (report-bench results :json size "r-m-f (defaults)" (ring-stream! (app (request!)))))

      (let [app (-> +handler+ (ring.middleware.format/wrap-restful-format
                                {:formats [:json-kw :edn :msgpack :yaml :transit-msgpack :transit-json]
                                 :charset ring.middleware.format-params/get-or-default-charset}))]
        (report-bench results :json size "r-m-f (tuned)" (ring-stream! (app (request!)))))

      (let [+handler+ (fn [request] {:status 200 :body (:body request)})
            app (-> +handler+
                    (ring.middleware.json/wrap-json-body)
                    (ring.middleware.json/wrap-json-response))]
        (report-bench results :json size "ring-json" (ring-stream! (app (request!)))))

      (let [app (-> +handler+ (middleware/wrap-format
                                (m/install m/default-options cheshire-format/format)))]
        (report-bench results :json size "muuntaja (cheshire)" (ring-stream! (app (request!)))))

      (let [app (-> +handler+ (middleware/wrap-format))]
        (report-bench results :json size "muuntaja (jsonista :input-stream)" (ring-stream! (app (request!)))))

      (let [app (-> +handler+ (middleware/wrap-format
                                (assoc m/default-options :return :bytes)))]
        (report-bench results :json size "muuntaja (jsonista :bytes)" (ring-stream! (app (request!)))))

      (let [app (-> +handler+ (middleware/wrap-format
                                (assoc m/default-options :return :output-stream)))]
        (report-bench results :json size "muuntaja (jsonista :output-stream)" (ring-stream! (app (request!))))))

    (let [dir (str *results-dir* "/middleware")]
      (save-results! (format "%s/json-results%s.edn" dir (next-number dir)) @results))))

;; file sizes about about the size in JSON. Smaller with transit.
(defn e2e-transit-comparison-different-payloads []
  (doseq [file ["dev-resources/json10b.json"
                "dev-resources/json100b.json"
                "dev-resources/json1k.json"
                "dev-resources/json10k.json"
                "dev-resources/json100k.json"]
          :let [data (cheshire/parse-string (slurp file))
                request (transit-request data)
                request! (request-stream request)]]

    (title file)

    (title "ring-middleware-format: TRANSIT-JSON-REQUEST-RESPONSE (defaults)")
    (let [app (-> +handler+ (ring.middleware.format/wrap-restful-format))]
      #_(println (str (ring-stream! (app (request!)))))
      (cc/quick-bench (ring-stream! (app (request!)))))

    (title "ring-middleware-format: TRANSIT-JSON-REQUEST-RESPONSE (tuned)")
    (let [app (-> +handler+ (ring.middleware.format/wrap-restful-format {:formats [:json-kw :edn :msgpack :yaml :transit-msgpack :transit-json]
                                                                         :charset ring.middleware.format-params/get-or-default-charset}))]
      #_(println (str (ring-stream! (app (request!)))))
      (cc/quick-bench (ring-stream! (app (request!)))))

    (title "ring-transit: TRANSIT-JSON-REQUEST-RESPONSE")
    (let [+handler+ (fn [request] {:status 200 :body (:body request)})
          app (-> +handler+
                  (ring.middleware.transit/wrap-transit-body)
                  (ring.middleware.transit/wrap-transit-response))]
      #_(println (str (ring-stream! (app (request!)))))
      (cc/quick-bench (ring-stream! (app (request!)))))

    (title "muuntaja: TRANSIT-JSON-REQUEST-RESPONSE, :input-stream")
    (let [app (-> +handler+ (middleware/wrap-format (assoc m/default-options :return :input-stream)))]
      #_(println (str (ring-stream! (app (request!)))))
      (cc/quick-bench (ring-stream! (app (request!)))))

    (title "muuntaja: TRANSIT-JSON-REQUEST-RESPONSE, :bytes")
    (let [app (-> +handler+ (middleware/wrap-format (assoc m/default-options :return :bytes)))]
      #_(println (str (ring-stream! (app (request!)))))
      (cc/quick-bench (ring-stream! (app (request!)))))

    (title "muuntaja: TRANSIT-JSON-REQUEST-RESPONSE, :output-stream")
    (let [app (-> +handler+ (middleware/wrap-format (assoc m/default-options :return :output-stream)))]
      #_(println (str (ring-stream! (app (request!)))))
      (cc/quick-bench (ring-stream! (app (request!)))))))

;;
;; interceptors
;;

(defn e2e-json-interceptor-comparison-different-payloads []
  (let [results (atom {})]
    (doseq [size ["10b" "100b" "1k" "10k" "100k"]
            :let [file (str "dev-resources/json" size ".json")
                  data (cheshire/parse-string (slurp file))
                  request (assoc (json-request data) :content-type "application/json")
                  request! (context-stream request)]]

      (title file)

      (let [negotiate-content (:enter (io.pedestal.http.content-negotiation/negotiate-content ["application/json" "application/edn" "application/transit+json"]))
            body-params (:enter (io.pedestal.http.body-params/body-params))
            json-body (:leave io.pedestal.http/json-body)]

        (let [handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :json-params)}))
              app (fn [ctx] (-> ctx negotiate-content body-params handler json-body :response))]
          (report-bench results :json size "pedestal (negotiate)" (fn-stream! (app (request!)))))

        (let [handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :json-params)}))
              app (fn [ctx] (-> ctx body-params handler json-body :response))]
          (report-bench results :json size "pedestal" (fn-stream! (app (request!))))))

      (let [{:keys [enter leave]} (interceptor/format-interceptor
                                    (assoc m/default-options :return :output-stream))
            handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :body-params)}))
            app (fn [ctx] (-> ctx enter handler leave :response))]
        (report-bench results :json size "muuntaja" (fn-stream! (app (request!)))))

      (let [{:keys [enter leave]} (interceptor/format-interceptor
                                    (assoc m/default-options :return :output-stream))
            handler (fn [ctx] (assoc ctx :response {:status 200 :body (-> ctx :request :body-params)}))
            app (fn [ctx] (-> ctx enter handler leave :response))]
        (report-bench results :json size "muuntaja (jackson)" (fn-stream! (app (request!))))))

    (let [dir (str *results-dir* "/interceptor")]
      (save-results! (format "%s/json-results%s.edn" dir (next-number dir)) @results))))

(defn request-streams []

  (let [r (request-stream +json-request+)]
    (title "request-stream (baseline)")
    (cc/quick-bench
      (r))))

;;
;; Run
;;

(def ^:private benchmarks
  [#'content-type-matching #'content-type #'accept #'negotiate-request #'identity-encode-decode
   #'parse-json #'ring-middleware-format-e2e #'ring-json-e2e #'muuntaja-e2e
   #'pedestal-interceptor-e2e #'interceptor-e2e #'request-streams
   #'e2e-json-comparison-different-payloads #'e2e-transit-comparison-different-payloads
   #'e2e-json-interceptor-comparison-different-payloads])

;; Runs every benchmark once, with criterium stubbed out, so they don't
;; silently break again.
(deftest benchmarks-test
  (let [results-dir (doto (File/createTempFile "muuntaja-perf" "")
                      (.delete)
                      (.mkdirs))]
    (try
      (with-redefs [cc/quick-benchmark* (fn [f _] (f) {:mean [0.0] :lower-q [0.0]})
                    cc/report-result (fn [& _])]
        (binding [*results-dir* (str results-dir)]
          (doseq [v benchmarks]
            (testing (:name (meta v))
              (is (do (with-out-str (v)) true))))))
      (finally
        (run! io/delete-file (reverse (file-seq results-dir)))))))

(comment
  (content-type-matching)
  (content-type)
  (accept)
  (negotiate-request)
  (identity-encode-decode)
  (parse-json)
  (ring-middleware-format-e2e)
  (ring-json-e2e)
  (muuntaja-e2e)
  (pedestal-interceptor-e2e)
  (interceptor-e2e)
  (request-streams)
  (e2e-json-comparison-different-payloads)
  (e2e-transit-comparison-different-payloads)
  (e2e-json-interceptor-comparison-different-payloads)
  ;; quick-bench means, `lein perf`, i7-5820K, Java 21
  ;; (two numbers: handler result / written to a stream):
  ;;
  ;; content-type-matching
  ;;   regex match (r-m-f style): JSON        473ns
  ;;   regex match (r-m-f style): TRANSIT     2.5µs
  ;;   exact match: JSON                       88ns
  ;;   exact match: TRANSIT                   593ns
  ;; content-type
  ;;   JSON                                   205ns
  ;;   TRANSIT                                216ns
  ;; accept
  ;;   TRANSIT                                225ns
  ;; negotiate-request
  ;;   JSON                                   1.1µs
  ;;   Transit                                6.6µs
  ;; identity-encode-decode
  ;;   naive                                  104ns
  ;;   request-format                         608ns
  ;;   request-format & response-format       995ns
  ;; parse-json
  ;;   muuntaja: parse-json-stream            565ns
  ;;   cheshire: parse-json-stream            2.6µs
  ;;   cheshire: parse-json-string            5.9µs
  ;; ring-middleware-format-e2e
  ;;   JSON-REQUEST                           5.8µs
  ;;   TRANSIT-REQUEST                         10µs
  ;;   JSON-REQUEST-RESPONSE (fixed charset)   17µs / 21µs
  ;;   JSON-REQUEST-RESPONSE                   17µs / 22µs
  ;;   TRANSIT-REQUEST-RESPONSE (fixed ch.)    31µs / 39µs
  ;;   TRANSIT-REQUEST-RESPONSE                30µs / 33µs
  ;; ring-json-e2e
  ;;   JSON-REQUEST                           3.8µs
  ;;   JSON-REQUEST-RESPONSE                  7.1µs / 11µs
  ;; muuntaja-e2e
  ;;   JSON-REQUEST                           1.4µs
  ;;   TRANSIT-REQUEST                        8.1µs
  ;;   JSON-REQUEST-RESPONSE                  2.2µs / 5.5µs
  ;;   TRANSIT-REQUEST-RESPONSE                19µs / 22µs
  ;; pedestal-interceptor-e2e
  ;;   JSON (negotiate-content)               9.9µs / 20µs
  ;;   JSON                                   4.3µs / 14µs
  ;;   TRANSIT (negotiate-content)             15µs / 31µs
  ;;   TRANSIT                                7.9µs / 19µs
  ;; interceptor-e2e
  ;;   JSON-REQUEST-RESPONSE                  2.1µs / 5.3µs
  ;;   TRANSIT-REQUEST-RESPONSE               8.1µs / 24µs
  ;; request-streams
  ;;   baseline                                40ns
  ;;
  ;; e2e-json-comparison-different-payloads (written to a stream)
  ;;                                       10b    100b     1k     10k    100k
  ;;   r-m-f (defaults)                   21µs    26µs   44µs   286µs   2.8ms
  ;;   r-m-f (tuned)                      23µs    27µs   47µs   296µs   3.2ms
  ;;   ring-json                         9.7µs    14µs   29µs   251µs   2.5ms
  ;;   muuntaja (cheshire)               7.8µs    10µs   39µs   284µs   2.9ms
  ;;   muuntaja (jsonista :input-stream) 4.8µs   7.4µs   20µs   140µs   1.3ms
  ;;   muuntaja (jsonista :bytes)        3.5µs   7.3µs   20µs   142µs   1.3ms
  ;;   muuntaja (jsonista :output-stream) 3.7µs  6.8µs   19µs   131µs   1.3ms
  ;;
  ;; e2e-transit-comparison-different-payloads (written to a stream)
  ;;                                       10b    100b     1k     10k    100k
  ;;   r-m-f (defaults)                   41µs    43µs   74µs   308µs   2.9ms
  ;;   r-m-f (tuned)                      35µs    43µs   67µs   314µs   2.6ms
  ;;   ring-transit                       25µs    35µs   58µs   362µs   2.9ms
  ;;   muuntaja :input-stream             20µs    23µs   49µs   278µs   2.2ms
  ;;   muuntaja :bytes                    19µs    25µs   50µs   278µs   2.4ms
  ;;   muuntaja :output-stream            17µs    25µs   46µs   269µs   2.2ms
  ;;
  ;; e2e-json-interceptor-comparison-different-payloads (written to a stream)
  ;;                                       10b    100b     1k     10k    100k
  ;;   pedestal (negotiate)               21µs    28µs   45µs   245µs   1.9ms
  ;;   pedestal                           11µs    14µs   34µs   230µs   2.0ms
  ;;   muuntaja                          4.9µs   7.4µs   20µs   127µs   1.4ms
  ;;   muuntaja (jackson)                4.6µs   6.8µs   19µs   133µs   1.2ms
  )

(comment
  (doseq [[type results] (read-string (slurp (format "perf/middleware/json-results%s.edn" (dec (next-number "perf/middleware")))))
          [size data] results
          :let [min-value (->> data vals (keep mean) (apply min))
                _ (printf "\n\u001B[35m%s (%s)\u001B[0m\n\n" type size)]
          [k v] data
          :let [m (mean v)]]
    (printf "\t%20s\t%10sns %5s\n" k m (-> (/ m min-value) (- 1) (* 100) int))))
