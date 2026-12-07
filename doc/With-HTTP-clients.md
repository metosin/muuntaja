# Usage with HTTP clients

Muuntaja doesn't depend on any HTTP client, but two functions in
`muuntaja.core` work on the plain request and response maps that Clojure
HTTP clients use:

* `format-client-request` encodes the request `:body` and sets the
  `content-type` and `accept` headers.
* `decode-response-body` decodes the response `:body` using its
  `Content-Type` header.

## Requests

```clj
(require '[muuntaja.core :as m])

(m/format-client-request {:body {:kikka 42}})
; {:body #object["[B" 0x1d07d794 "[B@1d07d794"],
;  :headers {"content-type" "application/json; charset=utf-8",
;            "accept" "application/json, application/edn;q=0.9, application/transit+json;q=0.9, application/transit+msgpack;q=0.9"}}
```

* The `:body` is Clojure data. It's encoded with the default format of the
  Muuntaja instance (JSON), or with the format given as the last argument. A
  body that is already encoded (a string, bytes) would be encoded again, so
  don't use `format-client-request` for those. The result is always a byte
  array, so the client knows its length and can send it again on a redirect.
* `content-type` names the format and the charset. A Content-Type header
  that the request already has (a string name, in any case) is replaced.
* `accept` lists the formats that the Muuntaja instance can decode, the
  default format first. An Accept header that the request already has (a
  string name, in any case) is kept.
* A request without a `:body` (or with a `nil` one) gets only the `accept`
  header.
* Other keys of the request are kept as they are. Don't use the client's own
  `:content-type` and `:accept` options (clj-http, hato) together with
  `format-client-request`: they set the same headers.

With your own Muuntaja instance and a format:

```clj
(def muuntaja (m/create))

(m/format-client-request muuntaja {:body {:kikka 42}} "application/transit+json")
; {:body #object["[B" ...],
;  :headers {"content-type" "application/transit+json; charset=utf-8",
;            "accept" "application/json, application/edn;q=0.9, ..."}}
```

## Responses

```clj
(m/decode-response-body response)
(m/decode-response-body muuntaja response)
```

* The format and charset come from the response `Content-Type` header, which
  is found in any case (`"Content-Type"`, `"content-type"`, ...).
* If the response has no Content-Type and its body is `nil` or empty, for
  example a `204 No Content`, it returns `nil`. So does an error response
  with no body: check the status first.
* It throws (`ex-data` has `:type :muuntaja/decode`) if the body can't be
  decoded: an unknown Content-Type (an HTML error page from a proxy, a
  `text/plain` error), no Content-Type with a body, or a malformed body. Check
  the status of the response before decoding the body if the server may
  answer with something else than your formats.
* Without a Content-Type, a body stream is read to see if it's empty. If the
  stream doesn't support mark/reset (most client streams don't), it has
  lost its first byte when `decode-response-body` throws: read the body from
  the `:response` in the `ex-data` of the exception instead.

Ask the client for the body as a stream or a byte array, not a string
(often the client's default): binary formats such as
`application/transit+msgpack` can't be read from a string, and with a stream
the client doesn't decode the body to a string first.

## Examples

These examples post `{:kikka 42}` as JSON and decode the response.

### clj-http

[clj-http](https://github.com/dakrone/clj-http) header maps ignore case.

```clj
(require '[clj-http.client :as http])
(require '[muuntaja.core :as m])

(-> (http/post "http://localhost:3000/api"
               (-> (m/format-client-request {:body {:kikka 42}})
                   (assoc :as :stream)))
    (m/decode-response-body))
; {:kikka 42}
```

clj-http throws on error statuses. With `:throw-exceptions false` you get
the response instead:

```clj
(let [response (http/get "http://localhost:3000/api"
                         (-> (m/format-client-request {})
                             (assoc :as :stream
                                    :throw-exceptions false)))]
  (if (http/success? response)
    (m/decode-response-body response)
    (do (some-> ^java.io.Closeable (:body response) .close) ; frees the connection
        (throw (ex-info "request failed" {:status (:status response)})))))
```

### hato

[hato](https://github.com/gnarroway/hato) gives response header names in
lower case.

```clj
(require '[hato.client :as hc])
(require '[muuntaja.core :as m])

(-> (hc/post "http://localhost:3000/api"
             (-> (m/format-client-request {:body {:kikka 42}})
                 (assoc :as :stream)))
    (m/decode-response-body))
; {:kikka 42}
```

### babashka/http-client

[babashka/http-client](https://github.com/babashka/http-client) gives
response header names in lower case.

```clj
(require '[babashka.http-client :as http])
(require '[muuntaja.core :as m])

(-> (http/post "http://localhost:3000/api"
               (-> (m/format-client-request {:body {:kikka 42}})
                   (assoc :as :stream)))
    (m/decode-response-body))
; {:kikka 42}
```

### http-kit

The [http-kit](https://github.com/http-kit/http-kit) client gives response
header names as keywords (`:content-type`), which `decode-response-body`
doesn't read. Turn them into strings first. http-kit also doesn't throw:
when the request fails, the response has an `:error` and no status.

```clj
(require '[org.httpkit.client :as http])
(require '[muuntaja.core :as m])

(let [{:keys [error status] :as response}
      @(http/request (-> (m/format-client-request {:body {:kikka 42}})
                         (assoc :url "http://localhost:3000/api"
                                :method :post
                                :as :stream)))]
  (cond
    error (throw error)
    (<= 200 status 299) (-> response
                            (update :headers update-keys name)
                            (m/decode-response-body))
    :else (throw (ex-info "request failed" {:status status}))))
; {:kikka 42}
```

`update-keys` is in Clojure 1.11 and later.
