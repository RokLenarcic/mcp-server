(ns org.clojars.roklenarcic.mcp-server.public-keys-test
  (:require [clojure.test :refer [deftest is]]
            [org.clojars.roklenarcic.mcp-server :as mcp]))

(deftest public-vars-preserve-existing-keywords
  (is (= [::mcp/supported-versions
          ::mcp/max-subscription-listeners ::mcp/max-subscription-uris
          ::mcp/on-subscribe ::mcp/can-receive-event? ::mcp/auto-notify-list-changes?
          ::mcp/max-content-stream-bytes
          ::mcp/expose-error-messages? ::mcp/page-size ::mcp/params-validator ::mcp/register-cancel
          ::mcp/server-info ::mcp/serde ::mcp/dispatch-table ::mcp/handlers
          ::mcp/request-id ::mcp/operation]
         [mcp/supported-versions
          mcp/max-subscription-listeners mcp/max-subscription-uris
          mcp/on-subscribe mcp/can-receive-event? mcp/auto-notify-list-changes?
          mcp/max-content-stream-bytes
          mcp/expose-error-messages? mcp/page-size mcp/params-validator mcp/register-cancel
          mcp/server-info mcp/serde mcp/dispatch-table mcp/handlers
          mcp/request-id mcp/operation])))
