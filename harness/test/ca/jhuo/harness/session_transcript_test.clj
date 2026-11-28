(ns ca.jhuo.harness.session-transcript-test
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.session-records :as records]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is]]))

(deftest transcript-pages-bound-unicode-and-preserve-facts-and-cursors
  (let [directory (temp-dir)
        large (apply str (repeat 5000 "汉🙂"))
        messages (mapv (fn [n] {:role (if (even? n) :user :assistant)
                                :content (if (= n 119) large (str "message " n))}) (range 120))]
    (with-open [s (store/open! directory)]
      (store/append-event! s "s" {:event/id "fork" :event/type :session/forked :session/id "s"
                                   :source/session "original" :source/seq 1 :source/digest "source"
                                   :messages messages})
      (store/append-event! s "s" {:event/id "queued" :event/type :input/queued :input/id "input"
                                   :mode :follow-up :content large :options {}})
      (let [facts (store/events s "s")
            page (records/transcript s "s" nil 10)
            older (records/transcript s "s" (:next-before page) 100)]
        (is (= (range 110 120) (map :index (:entries page))))
        (is (= {:total 120 :event/seq 2 :next-before 110}
               (select-keys page [:total :event/seq :next-before])))
        (is (= (range 10 110) (map :index (:entries older))))
        (is (true? (:truncated? (last (:entries page)))))
        (is (true? (:truncated? (first (:pending page)))))
        (is (= (apply str (repeat 2048 "汉🙂")) (:text (last (:entries page)))))
        (is (<= (alength (files/utf8 (:text (last (:entries page))))) 16384))
        (is (= facts (store/events s "s")))
        (is (= messages (:messages (records/session s "s" true))))
        (is (= {:title nil :archived false} (:metadata page)))
        (records/metadata! s "s" {:title "Archived conversation" :archived true})
        (is (empty? (:sessions (records/list-sessions s {}))))
        (is (= {:title "Archived conversation" :archived true}
               (:metadata (records/transcript s "s" nil 10))))
        (store/append-event! s "s" {:event/id "new" :event/type :user/message :content "new message"})
        (is (= (:entries older) (:entries (records/transcript s "s" 110 100))))
        (is (= [120] (mapv :index (:entries (records/transcript s "s" nil 1)))))
        (is (= :session/message-cursor (:error/type (error-data #(records/transcript s "s" 999 10)))))
        (is (= :session/page-limit (:error/type (error-data #(records/transcript s "s" nil 101)))))))
    (let [path (.resolve directory "harness.sqlite") digest (files/sha256-file path)]
      (with-open [reader (store/open-records! directory)]
        (is (= {:title "Archived conversation" :archived true}
               (:metadata (records/transcript reader "s" nil 40))))
        (is (= 121 (:total (records/transcript reader "s" nil 40))))
        (is (= "new message" (:text (last (:entries (records/transcript reader "s" nil 40)))))))
      (is (= digest (files/sha256-file path))))))
