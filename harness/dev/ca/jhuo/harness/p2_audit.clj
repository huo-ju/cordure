(ns ca.jhuo.harness.p2-audit
  "Read-only audit of a real-model store. Checks source provenance and reports
  known token usage without counting unknown interrupted responses as zero."
  (:require [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.store :as store]
            [clojure.pprint :as pprint]))

(defn- usage [events]
  (let [requested (filter #(= :model/requested (:event/type %)) events)
        completed (filter #(#{:model/result :model/failed} (:event/type %)) events)
        metadata (keep #(or (get-in % [:response :provider/metadata])
                            (get-in % [:error :details :provider/metadata])) completed)
        known (filter #(map? (:usage %)) metadata)
        sum (fn [path] (reduce + 0 (keep #(get-in % (into [:usage] path)) known)))]
    {:requests (count requested) :responses-with-usage (count known)
     :requests-with-unknown-usage (- (count requested) (count known))
     :provider-models (vec (sort (set (keep :model metadata))))
     :known-prompt-tokens (sum [:prompt_tokens])
     :known-completion-tokens (sum [:completion_tokens])
     :known-reasoning-tokens (sum [:completion_tokens_details :reasoning_tokens])
     :known-total-tokens (sum [:total_tokens])
     :known-cache-hit-tokens (sum [:prompt_cache_hit_tokens])
     :failures (mapv #(select-keys % [:request/id :error])
                     (filter #(= :model/failed (:event/type %)) events))}))

(defn audit! [directory destination]
  (with-open [s (store/open! directory)]
    (let [sessions (mapv :session_id (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" []))
          events (into {} (map (fn [session] [session (store/events s session)])) sessions)
          all-events (vec (mapcat val events))
          source-provenance
          (mapv
           (fn [package]
             (let [verified (packages/verify! s (:package-id package) (:worker-runtime-id package))
                   request (first (filter #(and (= :tool/requested (:event/type %))
                                                 (= (:created-command package) (get-in % [:command :command/id]))) all-events))
                   command (:command request)
                   proposed (filter #(= (:call/id command) (:call/id %))
                                    (mapcat #(get-in % [:response :calls])
                                            (filter #(= :model/result (:event/type %)) all-events)))
                   exact? (and (= "plugin_manager" (:tool command))
                               (= "save_package" (get-in command [:arguments :action]))
                               (= 1 (count proposed))
                               (= (select-keys command [:tool :call/id :arguments]) (first proposed))
                               (= (:source verified) (get-in command [:arguments :source]))
                               (= (schema/json-value (:manifest verified))
                                  (schema/json-value (get-in command [:arguments :manifest]))))]
               {:package-id (:package-id package) :source-sha256 (:source-sha256 package)
                :command/id (:created-command package) :call/id (:call/id command)
                :exact-model-submission? exact?}))
           (store/records s :packages))
          result {:format 1 :kind :real-model-provenance-and-usage
                  :store-directory (str directory)
                  :all-sources-match-model? (every? :exact-model-submission? source-provenance)
                  :packages source-provenance
                  :usage (usage all-events)
                  :sessions (into (sorted-map) (map (fn [[id facts]] [id (usage facts)])) events)}]
      (when-not (:all-sources-match-model? result)
        (throw (ex-info "Saved package differs from the recorded model submission"
                        {:error/type :acceptance/provenance :packages source-provenance})))
      (spit (str destination) (with-out-str (pprint/pprint result)))
      (prn (select-keys result [:all-sources-match-model? :usage]))
      result)))

(defn -main [& [directory destination]]
  (when-not (and directory destination)
    (throw (ex-info "Usage: p2-audit STORE AUDIT.edn" {:error/type :cli/arguments})))
  (audit! directory destination))
