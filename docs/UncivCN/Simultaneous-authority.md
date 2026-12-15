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

## Stage 1 acceptance

The core executor supports unit rename, movement, founding, combat, city purchases, and readiness. It validates control, turn, purchasing eligibility, and funds, and executes on an isolated copy. Rejections preserve the original checkpoint. Existing multiplayer entry points do not use this executor yet.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.multiplayer.AuthoritativeTurnExecutorTest' --tests 'com.unciv.logic.multiplayer.SimultaneousTurnOperationsTest'`.

Passed: rename followed by movement; unique unit identities after ordered purchases and serialization; isolated settler consumption; further actions after combat; rejection of unauthorized and late requests; no effects from unaffordable purchases; exactly one turn advance after readiness. Network behavior, authority takeover, and actual UI flows remain outside this stage.
