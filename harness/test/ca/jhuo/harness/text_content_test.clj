(ns ca.jhuo.harness.text-content-test
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.jobs :as jobs]
            [ca.jhuo.harness.rpc :as rpc]
            [ca.jhuo.harness.session-records :as records]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [ca.jhuo.harness.text-page :as text-page]
            [clojure.test :refer [deftest is]]))

(defn- collect-text [read-page]
  (loop [offset 0 digest nil chunks []]
    (let [page (read-page offset digest) chunks (conj chunks (:text page))]
      (if-let [next-offset (:next-offset page)]
        (recur next-offset (:sha256 page) chunks)
        (apply str chunks)))))

(deftest unicode-pages-preserve-all-characters-and-detect-changing-content
  (let [text (str "  first\r\n" (apply str (repeat 9000 "汉🙂")) "\nlast\n")]
    (doseq [limit [1 137 8192 16384]]
      (is (= text (collect-text #(text-page/page text %1 limit %2)))))
    (is (<= (alength (files/utf8 (:text (text-page/page (apply str (repeat 20000 "🙂")) 0 16384 nil)))) 65536))
    (is (= "" (:text (text-page/page "" 0 10 nil))))
    (is (nil? (:next-offset (text-page/page "🙂" 1 10 nil))))
    (is (= :content/changed (:error/type (error-data #(text-page/page (str text "new") 1 10 (files/sha256 text))))))
    (doseq [[offset limit digest] [[-1 1 nil] [0 0 nil] [0 16385 nil] [1.1 2 nil] [0 2 "bad"]]]
      (is (= :content/page (:error/type (error-data #(text-page/page text offset limit digest))))))
    (is (= :content/offset (:error/type (error-data #(text-page/page "x" 2 10 nil)))))))

(deftest individual-messages-and-tool-arguments-are-readable-without-changing-records
  (let [root (temp-dir) content (str (apply str (repeat 5000 "🙂\r\n")) "<script>not executable</script>")
        calls [{:tool "write" :call/id "call" :arguments {:content content :path "out.txt"}}]
        messages [{:role :user :content content} {:role :assistant :content "" :tool-calls calls}
                  {:role :tool :tool "write" :content {:ok true}}]]
    (with-open [s (store/open! root)]
      (store/append-event! s "history" {:event/id "fork" :event/type :session/forked :session/id "history"
                                       :source/session "original" :source/seq 1 :source/digest "source" :messages messages})
      (is (= content (collect-text #(records/message-content s "history" 0 "content" %1 133 %2)))))
    (let [db (.resolve root "harness.sqlite") digest (files/sha256-file db)]
      (with-open [s (store/open-records! root)]
        (let [server {:store s :closing? (atom false)}
              read-page (fn [part index offset sha]
                          (rpc/dispatch! server {:method "session.message" :params {:session "history" :part part :index index
                                                                                  :offset offset :limit 8192 :sha256 sha}}))]
          (is (= content (collect-text #(read-page "content" 0 %1 %2))))
          (is (= calls (files/decode (collect-text #(read-page "tool-calls" 1 %1 %2)))))
          (is (= {:ok true} (files/decode (:text (read-page "content" 2 0 nil)))))
          (is (= :session/message-cursor (:error/type (error-data #(read-page "content" 3 0 nil)))))
          (is (= :session/message-query (:error/type (error-data #(read-page "unknown" 0 0 nil)))))))
      (is (= digest (files/sha256-file db))))))

(deftest archived-files-and-output-retain-newlines-and-support-long-lines-offline
  (let [root (temp-dir) id "child" binding "job-binding"
        text (str "first\r\n" (apply str (repeat 35000 "汉🙂")) "\nlast\n")
        file {:path "nested/output.txt" :sha256 (files/sha256 text)}
        dir (files/mkdirs! (.resolve root (str "background-jobs/" (files/sha256 id))))
        artifact-dir (files/mkdirs! (.resolve dir "artifacts-1"))
        outcome {:status "completed" :result {:files [file]}}]
    (with-open [s (store/open! root)]
      (store/set-meta! s (str "platform.job/" (files/sha256 id))
                      (merge {:job/id id :session/id "owner" :kind "agent" :attempt 1 :binding binding} outcome))
      (files/write-new! (.resolve dir "reply-1") text)
      (files/write-new! (.resolve artifact-dir (files/sha256 (:path file))) text)
      (files/write-new! (.resolve dir "receipt-1.edn")
                       (files/encode {:binding binding :outcome outcome :hashes {"reply-1" (files/sha256 text)}})))
    (let [db (.resolve root "harness.sqlite") digest (files/sha256-file db)]
      (with-open [s (store/open-records! root)]
        (let [runtime {:store s :root (.resolve root "background-jobs")} server {:store s :closing? (atom false)}]
          (is (= text (collect-text #(jobs/artifact-content! runtime id "owner" (:path file) %1 8192 1 %2))))
          (is (= text (collect-text #(jobs/output-content! runtime id "owner" "reply" %1 8192 1 %2))))
          (is (= :workspace/line-limit (:error/type (error-data #(jobs/artifact! runtime id "owner" (:path file) 2 1 1)))))
          (is (= :job/access (:error/type (error-data #(jobs/artifact-content! runtime id "other" (:path file) 0 8192 1 nil)))))
          (is (= :job/artifact-unavailable (:error/type (error-data #(jobs/artifact-content! runtime id "owner" "../../unlisted" 0 8192 1 nil)))))
          (doseq [method ["job.output-content" "job.artifact-content"]]
            (is (= "first\r\n" (:text (rpc/dispatch! server {:method method :params (merge {:job-id id :offset 0 :limit 7 :attempt 1}
                                                                                        (if (= method "job.output-content") {:stream "reply"} {:path (:path file)}))}))))))
      (is (= digest (files/sha256-file db)))))))
