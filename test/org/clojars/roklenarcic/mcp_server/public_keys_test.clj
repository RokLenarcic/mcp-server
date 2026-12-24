(ns org.clojars.roklenarcic.mcp-server.public-keys-test
  (:require [clojure.test :refer [deftest is]]
            [org.clojars.roklenarcic.mcp-server :as mcp]))

(deftest public-vars-hold-expected-keywords
  (is (= [:server-info :serde :context :session-context-fn :dispatch
          :executor :scheduling :scheduled-executor :outbound-executor
          :supported-versions :page-size :params-validator
          :subscriptions? :max-subscription-listeners :max-subscription-uris
          :on-subscribe :can-receive-event? :auto-notify-list-changes?
          :max-content-stream-bytes :expose-error-messages?
          :tools :prompts :resources :resource-templates
          :completions :default-completion-handler :resources-provider
          ::mcp/request-id ::mcp/operation]
         [mcp/server-info mcp/serde mcp/context mcp/session-context-fn mcp/dispatch
          mcp/executor mcp/scheduling mcp/scheduled-executor mcp/outbound-executor
          mcp/supported-versions mcp/page-size mcp/params-validator
          mcp/subscriptions? mcp/max-subscription-listeners mcp/max-subscription-uris
          mcp/on-subscribe mcp/can-receive-event? mcp/auto-notify-list-changes?
          mcp/max-content-stream-bytes mcp/expose-error-messages?
          mcp/tools mcp/prompts mcp/resources mcp/resource-templates
          mcp/completions mcp/default-completion-handler mcp/resources-provider
          mcp/request-id mcp/operation])))
