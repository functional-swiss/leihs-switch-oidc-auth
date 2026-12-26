(ns fun.leihs-oidc.sign-in-flow-test
  "Complete sign-in through the HTTP server, with a stub that takes the
  place of the OpenID provider and of leihs. Everything runs on localhost."
  (:require
    [buddy.core.codecs :as codecs]
    [buddy.sign.jwt :as jwt]
    [cheshire.core :as json]
    [clj-http.client :as http]
    [clj-yaml.core :as yaml]
    [clojure.java.io :as io]
    [clojure.string :as string]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [fun.leihs-oidc.config-file :as config-file]
    [fun.leihs-oidc.http.server :as server]
    [fun.leihs-oidc.run :as run]
    [org.httpkit.server :as http-kit]
    [ring.util.codec :as codec])
  (:import
    [java.security KeyPairGenerator]
    [java.security.interfaces RSAPublicKey]
    [java.security.spec ECGenParameterSpec]
    [java.util Base64]))

(defn- ec-key-pair []
  (.generateKeyPair
    (doto (KeyPairGenerator/getInstance "EC")
      (.initialize (ECGenParameterSpec. "secp256r1")))))

(defn- rsa-key-pair []
  (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 2048))))

(defn- pem [label key]
  (str "-----BEGIN " label "-----\n"
       (.encodeToString (Base64/getMimeEncoder 64 (.getBytes "\n")) (.getEncoded key))
       "\n-----END " label "-----\n"))

(defn- base64url [^java.math.BigInteger n]
  (let [bytes (.toByteArray n)
        bytes (if (zero? (first bytes)) (byte-array (rest bytes)) bytes)]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes)))

(def leihs-keys (ec-key-pair))
(def service-keys (ec-key-pair))
(def idp-keys (rsa-key-pair))
(def foreign-keys (rsa-key-pair))

(def id-token* (atom nil))
(def leihs-requests* (atom []))
(def stub-port* (atom nil))
(def service-port* (atom nil))

(defn- stub-url [& path] (apply str "http://localhost:" @stub-port* path))

(defn- json-response [data]
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (json/generate-string data)})

(def user-info
  {:family_name "Muster"
   :given_name "Zoë"
   :swissEduIDLinkedAffiliation ["staff@example.org" "member@elsewhere.example"]
   :swissEduIDLinkedAffiliationMail ["zoe@example.org" "zoe@elsewhere.example"]})

(defn- stub-handler [{:keys [uri request-method body]}]
  (case uri
    "/openid-configuration"
    (json-response {:authorization_endpoint "https://idp.example.org/authorize"
                    :token_endpoint (stub-url "/token")
                    :userinfo_endpoint (stub-url "/userinfo")
                    :jwks_uri (stub-url "/keys")})
    "/keys"
    (let [^RSAPublicKey key (.getPublic idp-keys)]
      (json-response {:keys [{:kty "RSA" :kid "test-key" :use "sig" :alg "RS256"
                              :n (base64url (.getModulus key))
                              :e (base64url (.getPublicExponent key))}]}))
    "/token" (json-response {:access_token "access" :id_token @id-token*})
    "/userinfo" (json-response user-info)
    ; everything else is the leihs admin API
    (let [data (some-> body slurp not-empty (json/parse-string true))]
      (swap! leihs-requests* conj [request-method (codec/url-decode uri) data])
      (cond
        (and (= request-method :get) (string/starts-with? uri "/admin/users/")) {:status 404}
        (= [request-method uri] [:post "/admin/users/"]) (json-response (assoc data :id "user-1"))
        (= [request-method uri] [:get "/admin/groups/"])
        (json-response {:groups [{:id "g1" :org_id "staff"} {:id "g2" :org_id "switch-oidc"}]})
        :else (json-response {})))))

(defn- config-yaml []
  (yaml/generate-string
    {:service {:id "example" :external-base-url "https://leihs.example.org"
               :allowed-base-urls [(stub-url)]}
     :oidc {:client-id "client" :client-secret "secret"
            :config-url (stub-url "/openid-configuration")
            :scope "openid profile"}
     :leihs {:api-token "token" :organization "example.org"
             :user-create-defaults {:password_sign_in_enabled false
                                    :account_enabled true}
             :user-update-defaults {:account_enabled true}
             :group-create-defaults {:admin_protected true}
             :my-key-pair {:private-key (pem "PRIVATE KEY" (.getPrivate service-keys))
                           :public-key (pem "PUBLIC KEY" (.getPublic service-keys))
                           :algorithm "ES256"}
             :remote-key-pair {:public-key (pem "PUBLIC KEY" (.getPublic leihs-keys))
                               :algorithm "ES256"}}}
    :dumper-options {:flow-style :block}))

(defn- free-port []
  (with-open [socket (java.net.ServerSocket. 0)] (.getLocalPort socket)))

(defn- with-service [f]
  (let [stub (http-kit/run-server stub-handler {:port 0})
        config (java.io.File/createTempFile "config" ".yml")]
    (try
      (reset! stub-port* (:local-port (meta stub)))
      (reset! service-port* (free-port))
      (spit config (config-yaml))
      (run/run {:config-file (.getPath config)
                :http-cache-busting-enabled true
                :http-server-bind "localhost"
                :http-server-port @service-port*
                :http-server-threads 2})
      (f)
      (finally
        (server/stop)
        (stub)
        (io/delete-file config true)))))

(use-fixtures :once with-service)
(use-fixtures :each (fn [f] (reset! leihs-requests* []) (f)))

(defn- request [method path options]
  (http/request (merge {:method method
                        :url (str "http://localhost:" @service-port*
                                  "/authenticators/switch-open-id/example" path)
                        :redirect-strategy :none
                        :throw-exceptions false}
                       options)))

(defn- location-params [response]
  (-> response (get-in [:headers "Location"])
      (string/split #"\?" 2) second codec/form-decode))

(defn- leihs-token [claims]
  (jwt/sign (merge {:email "zoe@example.org"
                    :server_base_url (stub-url)
                    :path "/sign-in/external-authentication/example/sign-in"
                    :exp (+ 60 (quot (System/currentTimeMillis) 1000))}
                   claims)
            (.getPrivate leihs-keys) {:alg :es256}))

(defn- sign-in [token]
  (request :get "/request-sign-in" {:query-params {:token token}}))

(defn- redirect [state]
  (request :post "/protected/redirect" {:form-params {:state state :code "code"}}))

(defn- provider-answers-with! [claims key-pair]
  (reset! id-token*
          (jwt/sign (merge {:swissEduPersonUniqueID "123456@eduid.example"} claims)
                    (.getPrivate key-pair)
                    {:alg :rs256 :header {:kid "test-key"}})))

(deftest status
  (let [response (request :get "/status" {})]
    (is (= 200 (:status response)))
    (is (true? (get-in (json/parse-string (:body response) true) [:memory :ok?])))))

(deftest unknown-path
  (is (= 404 (:status (request :get "/protected/nothing" {})))))

(deftest complete-sign-in
  (let [to-provider (sign-in (leihs-token {}))
        {:strs [state nonce scope redirect_uri]} (location-params to-provider)]
    (testing "leihs sends the user to the provider"
      (is (= 302 (:status to-provider)))
      (is (= "openid profile" scope))
      (is (= "https://leihs.example.org/authenticators/switch-open-id/example/protected/redirect"
             redirect_uri)))
    (provider-answers-with! {:nonce nonce} idp-keys)
    (let [to-leihs (redirect state)
          token (get (location-params to-leihs) "token")]
      (testing "the provider sends the user back to leihs"
        (is (= 302 (:status to-leihs)))
        (is (string/starts-with?
              (get-in to-leihs [:headers "Location"])
              (stub-url "/sign-in/external-authentication/example/sign-in?token=")))
        (let [payload (jwt/unsign token (.getPublic service-keys) {:alg :es256})]
          (is (= {:email "zoe@example.org" :success true}
                 (select-keys payload [:email :success])))))
      (testing "the user is created with the config defaults and joins the groups"
        (is (= {:org_id "123456" :email "zoe@example.org" :organization "example.org"
                :firstname "Zoë" :lastname "Muster"
                :account_enabled true :password_sign_in_enabled false}
               (some (fn [[method uri data]]
                       (when (= [method uri] [:post "/admin/users/"]) data))
                     @leihs-requests*)))
        (is (= #{"/admin/groups/g1/users/user-1" "/admin/groups/g2/users/user-1"}
               (->> @leihs-requests* (filter #(= :put (first %))) (map second) set)))))
    (testing "the nonce works once"
      (is (= 500 (:status (redirect state)))))))

(deftest id-token-with-foreign-signature
  (let [{:strs [state nonce]} (location-params (sign-in (leihs-token {})))]
    (provider-answers-with! {:nonce nonce} foreign-keys)
    (is (= 500 (:status (redirect state))))
    (is (empty? @leihs-requests*))))

(deftest expired-sign-in-request
  (let [response (sign-in (leihs-token {:exp 1}))]
    (is (= 500 (:status response)))
    (is (string/includes? (:body response) "Authentication Error"))))

(deftest sign-in-request-with-foreign-signature
  (is (= 500 (:status (sign-in (jwt/sign {:email "zoe@example.org"}
                                         (.getPrivate service-keys) {:alg :es256}))))))

(def foreign-addresses
  [{:server_base_url "https://other.example.org"}
   {:server_base_url "http://localhost:1"}
   {:server_base_url "//localhost"}
   {:server_base_url "javascript:alert(1)"}
   {:server_base_url ""}
   {:server_base_url nil}
   {:path "0/"}
   {:path "@other.example/"}
   {:path ".other.example/"}])

(deftest foreign-return-address
  (testing "is refused before the user goes to the provider"
    (doseq [claims foreign-addresses]
      (let [response (sign-in (leihs-token claims))]
        (is (= 500 (:status response)) claims)
        (is (nil? (get-in response [:headers "Location"])) claims))))
  (testing "gets neither a request with the API token nor the signed result"
    (let [{:strs [nonce]} (location-params (sign-in (leihs-token {})))]
      (provider-answers-with! {:nonce nonce} idp-keys)
      (doseq [claims [{:server_base_url (str "http://127.0.0.1:" @stub-port*)}
                      {:path "@other.example/"}]]
        (let [response (redirect (jwt/sign {:sign_in_request_token (leihs-token claims)}
                                           (.getPrivate service-keys) {:alg :es256}))]
          (is (= 500 (:status response)) claims)
          (is (nil? (get-in response [:headers "Location"])) claims)))
      (is (empty? @leihs-requests*)))))

(deftest allowed-base-urls
  (let [config @config-file/config*
        status-for (fn [service base-url]
                     (reset! config-file/config* (update config :service merge service))
                     (:status (sign-in (leihs-token {:server_base_url base-url}))))]
    (try
      (testing "the default is external-base-url"
        (is (= 302 (status-for {:allowed-base-urls nil} "https://leihs.example.org")))
        (is (= 500 (status-for {:allowed-base-urls nil} (stub-url)))))
      (testing "the list replaces the default"
        (let [service {:allowed-base-urls ["https://lending.example.org" "https://LEIHS.example.org:443/"]}]
          (is (= 302 (status-for service "https://lending.example.org")))
          (is (= 302 (status-for service "https://leihs.example.org")))
          (is (= 500 (status-for service (stub-url))))))
      (finally (reset! config-file/config* config)))))
