# TODO

- review

I'd suggest reviewing subscriptions in this order, starting with the modern implementation:

| Step | File                                     | Focus                                   |
|-----:|------------------------------------------|-----------------------------------------|
|    1 | [subscriptions.md](doc/subscriptions.md) | Intended behavior and guarantees        |
|    2 | [registry.clj][registry]                 | Indexing, locking, membership snapshots |
|    3 | [subscriptions.clj:347–end][admission]   | Admission, filtering, registration      |
|    4 | [subscriptions.clj:232–346][fan-out]     | Fan-out, eligibility, revocation        |
|    5 | [subscriptions.clj:37–231][delivery]     | Delivery, conflation, listener lifecycle |
|    6 | [mailbox.clj][mailbox]                   | Backpressure and transport integration  |
|    7 | [server.clj:498–557][server]             | Public API                              |
|    8 | [handler_subscriptions_test.clj][tests]  | Behavioral guarantees and coverage      |

[registry]: src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions/registry.clj
[admission]: src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj#L347
[fan-out]: src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj#L232-L346
[delivery]: src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj#L37-L231
[mailbox]: src/main/org/clojars/roklenarcic/mcp_server/mailbox.clj
[server]: src/main/org/clojars/roklenarcic/mcp_server/server.clj#L498-L557
[tests]: test/org/clojars/roklenarcic/mcp_server/handler_subscriptions_test.clj


- review docs
