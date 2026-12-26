(ns fun.leihs-oidc.leihs.return-address
  (:refer-clojure :exclude [keyword str])
  (:require
    [clojure.string :as string]
    [fun.leihs-oidc.config-file :as config]
    [fun.leihs-oidc.utils.core :refer [str]])
  (:import
    [java.net URI URISyntaxException]))

(defn- origin
  "Scheme, host and port of an address; nil if it is not a plain web address."
  [address]
  (try
    (let [uri (URI. (str address))
          scheme (some-> uri .getScheme string/lower-case)
          default-port (get {"http" 80 "https" 443} scheme)]
      (when (and default-port (.getHost uri) (nil? (.getRawUserInfo uri)))
        [scheme
         (string/lower-case (.getHost uri))
         (if (neg? (.getPort uri)) default-port (.getPort uri))]))
    (catch URISyntaxException _ nil)))

(defn validate!
  "The API token and the signed result of a sign-in go to an address from the
  config only. Takes the data of the sign-in request and returns it."
  [{base-url :server_base_url path :path :as leihs-data}]
  (let [allowed (->> (config/allowed-base-urls) (keep origin) set)]
    (when-not (and (contains? allowed (origin base-url))
                   (contains? allowed (origin (str base-url path))))
      (throw (ex-info "The return address is not in allowed-base-urls."
                      {:status 403 :server_base_url base-url :path path})))
    leihs-data))
