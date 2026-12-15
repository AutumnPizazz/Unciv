# Simultaneous-turn authority refactor

Each room has one authoritative game state. Players submit intents with unique request IDs. A Kotlin client holding the current lease validates and executes them in server order. The Go service stores requests, outcomes and complete checkpoints without running game rules. Other clients apply published checkpoints without speculative world mutations or merging independently computed state diffs.

## Protocol invariants

- Receiving a request is separate from accepting its game effects. Invalid requests receive explicit rejections and do not block the queue.
- Execute on isolated copies; publish the checkpoint, progress and outcome in one server transaction.
- Lease tokens and checkpoint revisions fence stale authorities. A successor resumes from the published checkpoint; unpublished work may run again, published requests must not.
- Only the authority creates unit and city identities. Clients reference confirmed identities.
- Ready is an ordered request. Reject requests from a previous turn after advancement.
- Start with complete checkpoints; optimize transfers after measuring them.
- Migrate only when the legacy current turn has no operations. Never discard accepted legacy operations.

## Acceptance stages

1. Execution core: rename then move, concurrent purchases, valid requests following invalid ones and serialized recovery. Only authority copies execute intents.
2. Go protocol: authentication and membership, idempotent requests, ordered publication, checkpoint CAS, stale lease fencing, takeover and atomic save/preview publication.
3. Client integration: intents at View boundaries and core map/city/decision entry points; explicitly block unmigrated actions; retry locally journaled requests.
4. Two-client acceptance: concurrent requests, reconnect, authority takeover, late requests across turns and identical final checkpoints. Run existing multiplayer regressions, builds and documentation checks.

Commit each stage after its checks pass. Commit server changes separately in the private repository; the client repository does not track server source. Record only acceptance conclusions, commands and remaining limitations.
