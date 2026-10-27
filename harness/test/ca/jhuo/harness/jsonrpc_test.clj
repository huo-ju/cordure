(ns ca.jhuo.harness.jsonrpc-test
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jsonrpc :as wire]
            [ca.jhuo.harness.support :refer [error-data]]
            [clojure.test :refer [deftest is]])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]))

(deftest malformed-and-large-frames-do-not-consume-the-following-message
  (let [good {:jsonrpc "2.0" :id "中文" :method "system.info"}
        bytes (wire/encode-frame good)
        text (str "{broken}\n" (apply str (repeat 200 "x")) "\n" (String. bytes "UTF-8"))]
    (with-open [in (ByteArrayInputStream. (files/utf8 text))]
      (is (= -32700 (:rpc/code (ex-data (:error (wire/read-frame! in 100))))))
      (is (= -32700 (:rpc/code (ex-data (:error (wire/read-frame! in 100))))))
      (is (= good (:value (wire/read-frame! in 100))))
      (is (nil? (wire/read-frame! in 100)))))
  (let [out (ByteArrayOutputStream.)]
    (.write out (byte-array [(unchecked-byte 0xc3) (unchecked-byte 0x28) (byte 10)]))
    (.write out (files/utf8 "{}\n"))
    (with-open [in (ByteArrayInputStream. (.toByteArray out))]
      (is (= -32700 (:rpc/code (ex-data (:error (wire/read-frame! in 100))))))
      (is (= {} (:value (wire/read-frame! in 100)))))))

(deftest frames-count-utf8-bytes-and-json-depth-is-bounded
  (with-open [in (ByteArrayInputStream. (files/utf8 "\"λ\"\n\"λ\""))]
    (is (:error (wire/read-frame! in 3)))
    (is (= "λ" (:value (wire/read-frame! in 4))))
    (is (nil? (wire/read-frame! in 4))))
  (with-open [in (ByteArrayInputStream. (files/utf8 (str (apply str (repeat 102 "[")) "0"
                                                          (apply str (repeat 102 "]")) "\n{}\n")))]
    (is (:error (wire/read-frame! in 1000)))
    (is (= {} (:value (wire/read-frame! in 1000))))))

(deftest request-identities-and-notifications-follow-jsonrpc
  (doseq [id [nil "id" 42 1.5]]
    (let [request {:jsonrpc "2.0" :id id :method "test" :params {}}]
      (is (= request (wire/request! request)))
      (is (= id (:id (wire/response id {:ok true}))))))
  (is (= {:jsonrpc "2.0" :method "notify"} (wire/request! {:jsonrpc "2.0" :method "notify"})))
  (doseq [request [nil [] {:method "x"} {:jsonrpc "2.0" :method 1}
                   {:jsonrpc "2.0" :id {} :method "x"}
                   {:jsonrpc "2.0" :method "x" :params false}
                   {:jsonrpc "2.0" :method "x" :result 1}]]
    (is (= -32600 (:rpc/code (error-data #(wire/request! request)))))))
