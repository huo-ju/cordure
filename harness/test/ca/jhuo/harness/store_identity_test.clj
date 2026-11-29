(ns ca.jhuo.harness.store-identity-test
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files CopyOption]
           [java.nio.file.attribute FileAttribute]))

(deftest identity-survives-reopen-and-canonical-path-aliases
  (let [root (temp-dir)
        original (with-open [s (store/open! root)] (store/id s))
        alias (.resolve (temp-dir) "alias")]
    (is (re-matches #"store-[0-9a-f]{64}" original))
    (Files/createSymbolicLink alias root (make-array FileAttribute 0))
    (with-open [s (store/open! alias)]
      (is (= original (store/id s))))
    (let [database (.resolve root "harness.sqlite") before (files/sha256-file database)]
      (with-open [s (store/open-records! alias)]
        (is (= original (store/id s))))
      (is (= before (files/sha256-file database))))))

(deftest copied-and-recreated-databases-cannot-inherit-a-request-target
  (let [root (temp-dir) copied (temp-dir) other (temp-dir)
        original (with-open [s (store/open! root)] (store/id s))]
    (Files/copy (.resolve root "harness.sqlite") (.resolve copied "harness.sqlite") (make-array CopyOption 0))
    (with-open [copy (store/open! copied) independent (store/open! other)]
      (is (not= original (store/id copy)))
      (is (= 3 (count (set [original (store/id copy) (store/id independent)])))))
    (Files/delete (.resolve root "harness.sqlite"))
    (with-open [recreated (store/open! root)]
      (is (not= original (store/id recreated))))))

(deftest legacy-record-views-do-not-invent-or-write-an-identity
  (let [root (temp-dir)]
    (with-open [s (store/open! root)]
      (store/execute! s "DELETE FROM meta WHERE key='store/id'" []))
    (let [database (.resolve root "harness.sqlite") before (files/sha256-file database)]
      (with-open [reader (store/open-records! root)] (is (nil? (store/id reader))))
      (is (= before (files/sha256-file database))))
    (let [assigned (with-open [s (store/open! root)] (store/id s))]
      (is (string? assigned))
      (with-open [s (store/open! root)]
        (is (= assigned (store/id s)))
        (store/set-meta! s "store/id" "corrupt")
        (is (= :store/identity (:error/type (error-data #(store/id s)))))))))
