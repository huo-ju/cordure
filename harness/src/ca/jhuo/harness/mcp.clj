(ns ca.jhuo.harness.mcp
  "Explicit MCP configuration, initialization and a fixed tools catalog.
  Transports own their connections; the client never replays requests."
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.mcp.http :as http]
            [ca.jhuo.harness.mcp.stdio :as stdio]
            [ca.jhuo.harness.mcp.transport :as transport]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.nio.file Files LinkOption]
           [java.util UUID]))

(def protocol-version transport/protocol-version)
(def defaults {:timeout-ms 30000 :response-bytes 1048576 :protocol-version protocol-version})

(defn- env-name? [s] (and (string? s) (boolean (re-matches #"[A-Za-z_][A-Za-z0-9_]{0,127}" s))))
(defn configure! [options]
  (when-not (and (map? options)
                 (every? #{:transport :argv :directory :env-refs :url :credential :allow-http?
                           :timeout-ms :response-bytes :protocol-version} (keys options)))
    (transport/fail! :mcp/config))
  (let [config (merge defaults options)]
    (when-not (and (= protocol-version (:protocol-version config))
                   (integer? (:timeout-ms config)) (<= 1 (:timeout-ms config) 300000)
                   (integer? (:response-bytes config)) (<= 1024 (:response-bytes config) 4194304))
      (transport/fail! :mcp/config))
    (case (:transport config)
      "stdio"
      (let [argv (:argv config) directory (:directory config)]
        (when-not (and (vector? argv) (<= 1 (count argv) 128)
                       (every? #(and (string? %) (<= (count %) 8192) (not (str/includes? % "\u0000"))) argv)
                       (seq (first argv)) (.isAbsolute (files/path (first argv)))
                       (string? directory) (.isAbsolute (files/path directory))
                       (Files/isDirectory (files/path directory) (make-array LinkOption 0))
                       (not-any? #(contains? config %) [:url :credential :allow-http?])
                       (map? (get config :env-refs {})) (<= (count (:env-refs config)) 32)
                       (every? (fn [[k v]] (and (env-name? k) (env-name? v))) (:env-refs config)))
          (transport/fail! :mcp/config))
        (assoc config :directory (str (.toRealPath (files/path directory) (make-array LinkOption 0)))
               :env-refs (get config :env-refs {})))
      "http"
      (let [uri (try (URI. ^String (:url config)) (catch Exception _ (transport/fail! :mcp/config)))
            auth (:credential config)]
        (when-not (and (or (= "https" (.getScheme uri))
                           (and (= "http" (.getScheme uri)) (true? (:allow-http? config))))
                       (seq (.getHost uri)) (nil? (.getRawUserInfo uri)) (nil? (.getRawFragment uri))
                       (or (= -1 (.getPort uri)) (<= 1 (.getPort uri) 65535))
                       (not-any? #(contains? config %) [:argv :directory :env-refs]))
          (transport/fail! :mcp/config))
        (when (and auth
                   (not (and (map? auth) (= #{:env :prefix} (set (keys auth)))
                              (env-name? (:env auth)) (transport/safe-header? (:prefix auth)))))
          (transport/fail! :mcp/credential-config))
        config)
      (transport/fail! :mcp/config))))

(defn open!
  "Connect explicitly, discover a fixed tool catalog, and return a service handle.
  Capability changes require an explicit restart. No sampling or roots are granted."
  [config {:keys [credential notify! context unit]
           :or {credential #(System/getenv %) context {}}}]
  (let [changed? (atom false)
        unit (or unit (str "cordure-service-" (files/sha256 (str (UUID/randomUUID))) ".service"))
        connection (if (= "stdio" (:transport config))
                     (stdio/open! config credential changed? notify! unit)
                     (http/open! config credential changed? notify!))
        request! (:request! connection)]
    (try
      (let [initialized (request! "initialize" {:protocolVersion protocol-version :capabilities {}
                                               :clientInfo {:name "cordure-harness" :version "1"}} context)]
        (when-not (and (= protocol-version (:protocolVersion initialized))
                       (map? (get-in initialized [:capabilities :tools]))
                       (map? (:serverInfo initialized))
                       (every? #(and (string? %) (<= 1 (count %) 256))
                               ((juxt :name :version) (:serverInfo initialized))))
          (transport/fail! :mcp/negotiation))
        ((:notify! connection) "notifications/initialized" {})
        (let [tools
              (loop [cursor nil seen #{} tools []]
                (when (>= (count seen) 16) (transport/fail! :mcp/catalog-size))
                (let [page (request! "tools/list" (cond-> {} cursor (assoc :cursor cursor)) context)
                      entries (:tools page) next-cursor (:nextCursor page)]
                  (when-not (and (vector? entries) (<= (+ (count tools) (count entries)) 256)
                                 (or (nil? next-cursor) (and (string? next-cursor) (<= 1 (count next-cursor) 8192)
                                                           (not (contains? seen next-cursor)))))
                    (transport/fail! :mcp/catalog))
                  (doseq [tool entries]
                    (when-not (and (map? tool) (string? (:name tool)) (<= 1 (count (:name tool)) 128)
                                   (map? (:inputSchema tool)) (= "object" (get-in tool [:inputSchema :type]))
                                   (or (nil? (:description tool)) (and (string? (:description tool)) (<= (count (:description tool)) 8192))))
                      (transport/fail! :mcp/catalog)))
                  (if next-cursor (recur next-cursor (conj seen next-cursor) (into tools entries))
                      (into tools entries))))]
          (when-not (= (count tools) (count (distinct (map :name tools)))) (transport/fail! :mcp/catalog))
          {:info {:protocol-version protocol-version :server-info (select-keys (:serverInfo initialized) [:name :version])}
           :tools (mapv #(select-keys % [:name :description :inputSchema :outputSchema :annotations]) tools)
           :alive? (:alive? connection) :close! (:close! connection)
           :invoke! (fn [tool arguments ctx]
                      (when @changed? (transport/fail! :mcp/catalog-changed))
                      (let [result (request! "tools/call" {:name tool :arguments arguments} ctx)]
                        (when-not (and (map? result) (vector? (:content result))
                                       (or (not (contains? result :isError)) (boolean? (:isError result))))
                          (transport/fail! :mcp/result))
                        result))}))
      (catch Throwable e ((:close! connection)) (throw e)))))
