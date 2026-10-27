(ns ca.jhuo.harness.workspace-test
  (:require [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.string :as str]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files LinkOption OpenOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(def unicode-piece (gen/fmap #(apply str %) (gen/vector (gen/elements ["a" "中" "😀" "é" " " ""] ) 0 12)))

(defspec generated-edits-match-independent-segment-assembly 100
  (prop/for-all [pieces (gen/vector unicode-piece 1 12)
                replacements (gen/vector unicode-piece 12)
                crlf? gen/boolean bom? gen/boolean]
    (let [newline (if crlf? "\r\n" "\n")
          bom (if bom? "\uFEFF" "")
          markers (mapv #(str "<old:" % ">") (range (count pieces)))
          original (str bom (apply str (map #(str %1 %2 newline) pieces markers)))
          expected (str bom (apply str (map #(str %1 %2 newline) pieces replacements)))
          edits (mapv #(hash-map :old_text %1 :new_text %2) markers replacements)]
      (= expected (:content (workspace/edit-content original edits))))))

(defspec generated-windows-page-unicode-without-loss 100
  (prop/for-all [raw (gen/vector unicode-piece 0 25) trailing? gen/boolean
                limit (gen/choose 1 7) extra (gen/choose 0 50)]
    (let [lines (mapv #(str % "·") raw)
          text (str (str/join "\n" lines) (when (and trailing? (seq lines)) "\n"))
          cap (+ extra (reduce max 1 (map #(inc (alength (.getBytes ^String % "UTF-8"))) lines)))
          pages (loop [offset 1 result []]
                  (let [page (workspace/window text offset limit cap)
                        result (conj result page)]
                    (if (pos? (:next-offset page)) (recur (:next-offset page) result) result)))
          actual (vec (mapcat :lines pages))]
      (and (= (mapv #(hash-map :number %1 :text %2) (range 1 (inc (count lines))) lines) actual)
           (every? #(<= (reduce + (map (fn [line] (inc (alength (.getBytes ^String (:text line) "UTF-8")))) (:lines %))) cap) pages)
           (every? #(= (count lines) (:total-lines %)) pages)))))

(defspec one-invalid-hunk-never-publishes-other-hunks 100
  (prop/for-all [piece unicode-piece]
    (let [root (temp-dir) ws (workspace/open! root {}) original (str "<unique>" piece)
          _ (files/write-new! (.resolve root "x") original)
          failure (error-data #(workspace/prepare-mutation!
                               ws :edit {:path "x" :expected_version (files/sha256 original)
                                         :edits [{:old_text "<unique>" :new_text "changed"}
                                                 {:old_text "<absent>" :new_text "bad"}]} {}))]
      (and (= :workspace/edit-not-found (:error/type failure))
           (= original (slurp (str (.resolve root "x"))))))))

(deftest literal-edits-are-pure-and-validated-against-the-original
  (let [original "\uFEFFalpha\r\nbeta\r\ngamma\r\n"
        edits [{:old_text "alpha\nbeta" :new_text "one\ntwo"}
               {:old_text "gamma" :new_text "three"}]
        result (workspace/edit-content original edits)]
    (is (= "\uFEFFone\r\ntwo\r\nthree\r\n" (:content result)))
    (is (= [1 3] (mapv :line (:changes result))))
    (is (= result (workspace/edit-content original edits))))
  (doseq [[text edits code]
          [["abc" [{:old_text "a" :new_text "x"} {:old_text "x" :new_text "z"}] :workspace/edit-not-found]
           ["aaa" [{:old_text "aa" :new_text "b"}] :workspace/edit-ambiguous]
           ["abcde" [{:old_text "abc" :new_text "x"} {:old_text "cde" :new_text "y"}] :workspace/edit-overlap]
           ["a\r\nb\nc" [{:old_text "a" :new_text "z"}] :workspace/line-endings]
           ["a" [] :workspace/edits]
           ["a" [{:old_text "" :new_text "z"}] :workspace/edits]]]
    (is (= code (:error/type (error-data #(workspace/edit-content text edits)))))))

(deftest windows-preserve-unicode-and-state-the-continuation
  (is (= {:lines [{:number 1 :text "中文"}] :total-lines 3 :truncated true :next-offset 2}
         (workspace/window "中文\nsecond\nthird\n" 1 10 8)))
  (is (= [{:number 2 :text "second"} {:number 3 :text "third"}]
         (:lines (workspace/window "中文\nsecond\nthird\n" 2 10 100))))
  (is (= {:lines [] :total-lines 0 :truncated false :next-offset 0} (workspace/window "" 1 20 100)))
  (is (= :workspace/line-limit (:error/type (error-data #(workspace/window "中文" 1 1 3)))))
  (is (= :workspace/offset (:error/type (error-data #(workspace/window "a" 3 1 100))))))

(deftest reads-return-versions-and-enforce-workspace-boundaries
  (let [root (temp-dir) outside (temp-dir) ws (workspace/open! root {})]
    (files/write-new! (.resolve root "README.md") "hello\n")
    (files/write-new! (.resolve root "AGENTS.md") "Keep changes small.")
    (files/write-new! (.resolve outside "secret") "outside")
    (Files/createSymbolicLink (.resolve root "link") outside (make-array FileAttribute 0))
    (let [r (workspace/read! ws {:path "README.md"} {})]
      (is (= (files/sha256 "hello\n") (:version r)))
      (is (= ["AGENTS.md"] (mapv :path (:instructions r)))))
    (is (= "absent" (:version (workspace/read! ws {:path "new.clj"} {}))))
    (doseq [p ["../secret" (str (.resolve outside "secret")) ".git/config" "x/../README.md"]]
      (is (= :workspace/path (:error/type (error-data #(workspace/read! ws {:path p} {}))))))
    (is (= :workspace/symlink (:error/type (error-data #(workspace/read! ws {:path "link/secret"} {})))))
    (Files/write (.resolve root "binary") (byte-array [0 1]) (make-array OpenOption 0))
    (Files/write (.resolve root "invalid") (byte-array [(unchecked-byte 255)]) (make-array OpenOption 0))
    (is (= :workspace/binary (:error/type (error-data #(workspace/read! ws {:path "binary"} {})))))
    (is (= :workspace/encoding (:error/type (error-data #(workspace/read! ws {:path "invalid"} {})))))))

(deftest modifications-use-observed-versions-and-reconcile-committed-content
  (let [root (temp-dir) ws (workspace/open! root {}) target (.resolve root "code.clj")
        _ (files/write-new! target "(+ 1 2)\n")
        permissions (PosixFilePermissions/fromString "rwxr-x---")
        _ (Files/setPosixFilePermissions target permissions)
        snapshot (workspace/read! ws {:path "code.clj"} {})
        prepared (workspace/prepare-mutation! ws :edit
                                              {:path "code.clj" :expected_version (:version snapshot)
                                               :edits [{:old_text "(+ 1 2)" :new_text "(+ 1 3)"}]} {})]
    (is (= "(+ 1 2)\n" (slurp (str target))))
    (is (= "applied" (:status (workspace/mutate! ws prepared {} false))))
    (is (= "(+ 1 3)\n" (slurp (str target))))
    (is (= permissions (Files/getPosixFilePermissions target (make-array LinkOption 0))))
    (is (= "reconciled" (:status (workspace/mutate! ws prepared {} true))))
    (spit (str target) "someone else\n")
    (is (= :workspace/stale (:error/type (error-data #(workspace/mutate! ws prepared {} true)))))
    (is (= "someone else\n" (slurp (str target))))))

(deftest create-is-no-clobber-and-cancellation-after-publication-keeps-the-receipt
  (let [root (temp-dir) ws (workspace/open! root {})
        prepared (workspace/prepare-mutation! ws :write {:path "new.txt" :expected_version "absent" :content "ours"} {})
        competitor (assoc ws :fault (fn [stage _]
                                     (when (= :workspace-before-publish stage)
                                       (files/write-new! (.resolve root "new.txt") "theirs"))))]
    (is (= :workspace/stale (:error/type (error-data #(workspace/mutate! competitor prepared {} false)))))
    (is (= "theirs" (slurp (str (.resolve root "new.txt"))))))
  (let [root (temp-dir) ws (workspace/open! root {}) cancelled (atom false)
        prepared (workspace/prepare-mutation! ws :write {:path "new.txt" :expected_version "absent" :content "done"} {})
        ws (assoc ws :fault (fn [stage _] (when (= :workspace-published stage) (reset! cancelled true))))]
    (is (= "applied" (:status (workspace/mutate! ws prepared {:cancelled? #(deref cancelled)} false))))
    (is @cancelled)
    (is (= "done" (slurp (str (.resolve root "new.txt")))))))

(deftest nested-instructions-are-returned-before-an-uninformed-write
  (let [root (temp-dir) _ (files/mkdirs! (.resolve root "src"))
        _ (files/write-new! (.resolve root "src/AGENTS.md") "Use pure functions.")
        ws (workspace/open! root {}) args {:path "src/new.clj" :content "(ns new)" :expected_version "absent"}
        rejected (error-data #(workspace/prepare-mutation! ws :write args {}))
        context {:state {:messages [{:role :tool :content {:error {:details (dissoc rejected :error/type)}}}]}}
        prepared (workspace/prepare-mutation! ws :write args context)]
    (is (= :workspace/instructions-required (:error/type rejected)))
    (is (= ["src/AGENTS.md"] (mapv :path (:instructions rejected))))
    (spit (str (.resolve root "src/AGENTS.md")) "Changed rule.")
    (is (= :workspace/instructions-changed (:error/type (error-data #(workspace/mutate! ws prepared context false)))))
    (is (Files/notExists (.resolve root "src/new.clj") (make-array LinkOption 0)))))

(deftest discovery-uses-ignore-rules-and-treats-patterns-as-data
  (let [root (temp-dir) ws (workspace/open! root {})]
    (doseq [[name text] [[".gitignore" "ignored.txt\n"] ["ignored.txt" "-needle"]
                        ["b.txt" "-needle\n"] ["a.txt" "-needle\n"] [".hidden.txt" "-needle\n"]]]
      (files/write-new! (.resolve root name) text))
    (is (= [".hidden.txt" "a.txt" "b.txt"] (:results (workspace/search! ws :glob {:pattern "*.txt"} {}))))
    (let [r (workspace/search! ws :grep {:pattern "-needle" :literal true :limit 2} {})]
      (is (= [".hidden.txt" "a.txt"] (mapv :path (:results r))))
      (is (= 3 (:total r)))
      (is (false? (:complete r))))
    (is (= {:results [] :complete true :total 0} (workspace/search! ws :grep {:pattern "not present"} {})))
    (is (= :workspace/search-failed (:error/type (error-data #(workspace/search! ws :grep {:pattern "["} {})))))))

(deftest coding-tool-contracts-use-the-supported-schema-vocabulary
  (doseq [[name descriptor] coding/tool-contracts]
    (testing name
      (is (map? (schema/assert-schema! (:input-schema descriptor))))
      (is (map? (schema/assert-schema! (:output-schema descriptor)))))))

(deftest grep-accepts-a-file-without-expanding-its-search-scope
  (let [root (temp-dir) outside (temp-dir) ws (workspace/open! root {})]
    (files/mkdirs! (.resolve root "src"))
    (files/write-new! (.resolve root "src/one.clj") "before\nneedle\n")
    (files/write-new! (.resolve root "src/two.clj") "needle\n")
    (files/write-new! (.resolve outside "private") "needle\n")
    (Files/createSymbolicLink (.resolve root "linked") (.resolve outside "private") (make-array FileAttribute 0))
    (let [result (workspace/search! ws :grep {:path "src/one.clj" :pattern "needle"} {})]
      (is (= [{:path "src/one.clj" :line 2 :text "needle" :truncated false}] (:results result)))
      (is (true? (:complete result)))
      (is (= 1 (:total result))))
    (is (= ["src/one.clj" "src/two.clj"]
           (mapv :path (:results (workspace/search! ws :grep {:path "src" :pattern "needle"} {})))))
    (is (= :workspace/not-directory
           (:error/type (error-data #(workspace/search! ws :glob {:path "src/one.clj" :pattern "*"} {})))))
    (is (= :workspace/symlink
           (:error/type (error-data #(workspace/search! ws :grep {:path "linked" :pattern "needle"} {})))))
    (is (= :workspace/path
           (:error/type (error-data #(workspace/search! ws :grep {:path "../private" :pattern "needle"} {})))))
    (is (= :workspace/search-path
           (:error/type (error-data #(workspace/search! ws :grep {:path "missing" :pattern "needle"} {})))))))
