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

## Stage 2 acceptance

The private Go service implements the v3 ordered intent queue, request idempotency across turns, lease renewal and takeover, and ordered atomic publication of checkpoints, previews and outcomes. Access requires membership; expired credentials cannot publish. Migration and room creation require explicit activation, after which legacy writes are rejected.

Validation in the private service directory: `go build ./...`, `go vet ./...`, `golangci-lint run ./...`, and `golangci-lint fmt --diff ./...`. Local HTTP protocol checks passed membership checks, retries and payload conflicts, concurrent ordering, rejected transactions without side effects, takeover after actual lease expiry, and outcome pagination.

Limitations: Go does not validate game rules or prevent cheating. Authoritative rooms do not support rollback or automatic timeout readiness yet. The production service remains unverified.

## Stage 3 acceptance

`AuthoritativeTurnSession` serializes client requests and observations, persisting pending intents and the outcome cursor. Lost receipt responses retry with the original request ID; requests remain until their published outcomes arrive. Execution copies pass through save serialization to avoid mutable references shared by `GameInfo.clone()`. Execution exceptions explicitly reject the request and discard its copy, preserving the checkpoint for later requests. Network failures retry, and replacing a screen does not read historical refusals again.

New simultaneous rooms can select “Authoritative turn synchronization” (renamed as a formal option and enabled by default in stage 11); the server must advertise v3 support. The world screen applies complete published checkpoints. Confirmation and reconnection block new actions, and refusal reasons appear on the updated screen.

Wired entry points: unit rename, single-unit and group movement, swapping, automated exploration and automation, unit/city attacks, nuclear attacks, air sweeps, founding, skipping units, basic unit stances and preparation actions, stopping movement/exploration/automation, promotion, upgrades (single and all), disbanding, saving default promotions, tile improvements and road connections, great-person actions and unit gifting; city production queue add/remove/reorder, construction disabling/enabling, city rename/annex/raze, building sales, tile purchase/claim, worked and locked tiles, focus/specialists/avoid growth, standard and variable purchases and tile-targeted construction; spy movement, hideout, counter-intelligence and coups; diplomacy war/peace/denunciation/friendship/demands/protection/gifts/tribute/marriage and trade propose/retract/accept/decline; free great-person selection, research queues/free technologies, policies/policy branches, gold-to-science conversion, and readiness. Published checkpoints can refresh open city, empire overview, espionage, diplomacy, and great-person selection screens.

Unmigrated entries are disabled at this stage: religion and unit special actions outside the allowlist (religion was added in stage 5). Disabling an entry does not complete its migration; event popup handling, a full audit of mod entry points, automatic timeout readiness, and rollback are also outstanding.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.multiplayer.AuthoritativeTurn*Test'`. Covers intent submission without confirmed-state mutations, request and observation-cursor recovery, legacy-protocol isolation, production/research/policy validation, and isolated execution. Real desktop and Android interaction flows still require separate acceptance.

## Stage 4 acceptance

A local real Go service and two independent Kotlin sessions passed 12 ordered requests: rename then move, conflicting movement rejection, unique identities after concurrent purchases, retry after a lost receipt response, session restart, takeover after unpublished execution and lease release, continuation after invalid/exceptional requests, and rejection of late requests across turns. Four requests were explicitly rejected. Final revision and processed sequence were both 12; both journals emptied, complete checkpoints were byte-identical, and replacing a session did not return historical refusals again.

Validation commands (set `PLAYTEST_OUTPUT_ROOT` to select an artifact directory):

```bash
./playtest-sim/run.sh authority
./playtest-sim/run.sh
./playtest-sim/run.sh real
./gradlew :tests:test desktop:dist :android:compileDebugKotlin
cd docs-vitepress
npm run docs:build
node scripts/check-docs-links.mjs .vitepress/dist
```

Legacy three-turn simulations passed with both the embedded service and real Go, as did real-Go restart-vote regressions. The full suite had 1711 tests: 1681 passed and 30 skipped; simulations requiring local-service configuration ran separately through the scripts above. Desktop JAR packaging, Android Kotlin compilation, documentation builds, and checks of 9684 internal links passed.

Conclusion: the authority queue and checkpoint architecture now has a verifiable local execution loop, supporting further action migration. This does not establish readiness for ordinary players: independent desktop/Android UI flows, complete games, mobile background recovery, the production service, and large-save performance remain unverified. Unmigrated actions, automatic timeout readiness, and rollback remain unavailable. This stage deliberately releases the lease for takeover; actual lease-expiry fencing is covered by the stage 2 protocol checks.

## Stage 5 acceptance

Religion and World Congress voting are wired. The unit actions FoundReligion, EnhanceReligion, SpreadReligion, and RemoveHeresy are allowed for authoritative `unit.action` execution on isolated copies. Religion pickers submit `religion.pantheon`, `religion.found`, `religion.enhance`, and `religion.freeBeliefs` through the View API; the authority validates religion state, icon and display name, belief types and counts, uniqueness, and conditions before executing. Diplomatic votes submit `civ.diplomaticVote`, and result-screen acknowledgement submits `civ.dismissDiplomaticVotingResults` into the checkpoint. The world screen no longer reopens decision screens while waiting for authority confirmation.

Still unmigrated: event popups (`AlertPopup`) and their side-effecting choices remain disabled, mod unit special actions are not allowlisted, and automatic timeout readiness and rollback remain unavailable.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.multiplayer.AuthoritativeTurn*Test'`. Covers religion unit actions, founding and enhancement, spreading and heresy removal, belief count/type validation, voting and result acknowledgement, intent submission without confirmed-state mutation, and legacy-protocol isolation. Real desktop and Android interaction flows still require separate acceptance.

## Stage 6 acceptance

Event popups submit `alert.resolve` intents carrying the popup type, value, and chosen action. The authority confirms the alert still exists in the checkpoint, executes side-effecting choices on the isolated copy, and removes the alert. Covered decisions include conquered, traded, and marriage cities; war and peace; declarations of friendship; demands; protection and alliance incidents; returned or kept captured civilians; denunciations; event popups; and informational acknowledgements. Stale alerts may be dismissed only where explicitly allowed. Authoritative combat no longer auto-resolves player city conquests; it queues a decision popup instead. Floating mod events submit `event.choose` by event name and choice index and trigger only while available.

In authority mode `AlertPopup` no longer mutates confirmed state directly: buttons submit intents, click-behind closing is disabled, and popups do not reopen while confirmation is pending. The legacy protocol keeps its recording path. `RenderEvent` supports both popup events and floating tutorial/mod events.

Still unmigrated: mod unit special actions outside the allowlist remain unwired, automatic timeout readiness and rollback remain unavailable, and real event-popup UI flows still require separate acceptance.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.multiplayer.AuthoritativeTurn*Test' --tests 'com.unciv.logic.battle.BattleTest'`. Covers authority-copy city conquest popups and resolutions, friendship/demand/denunciation alerts, stale dismissal, and combat regression.

## Stage 7 acceptance

Authoritative rooms support automatic timeout readiness. When reading the authority queue, the service treats checkpoint-finished players and pending current-turn ready intents as ready, then measures `simultaneousTurnTimeoutMinutes` from the first non-timeout ready intent or the absent player's most recent non-ready request in the current turn; `0` waits forever. On expiry, the same transaction idempotently inserts a server-generated `turn.ready` intent for each absent player (marked `timeout: true` with that player's civilization ID). A lease-holding client executes it in order like any ready request without changing game-rule execution. Clients parse the marker field while existing ready and turn-advance handling stay unchanged. The new-game “Simultaneous turn timeout” selector is available again for authoritative rooms instead of being forced to 0.

Still unmigrated: mod unit special actions outside the allowlist remain unwired and rollback remains unavailable. Real desktop/Android UI flows, complete games, and the production service still require separate acceptance.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.multiplayer.AuthoritativeTurn*Test'`; in the service directory `go build ./...`, `go vet ./...`, `golangci-lint run ./...`, and `golangci-lint fmt --diff ./...`. A local SQLite protocol check covered generating absent-player timeout intents, idempotency across repeated reads, not timing out early, and disabled timeout.

## Stage 8 acceptance

Administrators can roll back authoritative rooms. Rollback removes saves and previews after the target turn, keeps the target save and preview marked as authoritative, preserves request sequence history, marks unprocessed old requests as explicit rejections (“The request was discarded by a game rollback”), increments the checkpoint revision, and revokes the lease in one transaction. Later requests continue from increasing sequences, while stale authority tokens and revisions cannot publish. Clients detect the new revision, apply the rolled-back checkpoint, and confirm rejected pending operations. Timeout-ready request IDs now include the allocated sequence so a rolled-back turn can generate timeout readiness again. Missing rejection-reason translations added by earlier authoritative stages were also filled in.

Still unmigrated: mod unit special actions outside the allowlist remain unwired. Real desktop/Android UI flows, complete games, and the production service still require separate acceptance.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.multiplayer.AuthoritativeTurn*Test'`; in the service directory `go build ./...`, `go vet ./...`, `golangci-lint run ./...`, and `golangci-lint fmt --diff ./...`. A local SQLite protocol check covered deleting later turns, preserving the authority marker on the target save, rejecting pending requests, incrementing the revision, continuity of processed sequence and next sequence, and reading the rolled-back checkpoint.

## Stage 9 acceptance

Remaining mod unit actions and UI entries are wired. `TriggerUnique` joins the authoritative unit-action allowlist, requires the unique text as its id, and is validated and executed by `UnitActions` on the isolated copy. `MapUnitView.tryInvokeTriggerUniqueAction` and `tryActivateUnitActionUnique` submit intents on authoritative clients. Policy-picker and spy-prompt dismissals persist through `civ.dismissPolicyPicker` and `civ.dismissMoveSpies`. Unit-overview promotion and upgrade entries follow authority permissions, and clicking city-state quests no longer records a state-change operation. Authority execution copies reuse the loaded ruleset instead of rebuilding the combined ruleset per request, keeping test mod objects consistent.

All existing game-state-mutating UI entries either submit intents or are hidden in authority mode; debugging entries such as the developer console are not normal gameplay entry points and remain outside authority synchronization.

Remaining: real desktop/Android UI and complete-game acceptance, mobile background recovery, the production service, and very large save performance validation.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.multiplayer.AuthoritativeTurn*Test'`. Covers id validation and isolated execution of mod-triggered unit actions, rejection of missing ids, dismissal persistence, View API intent-only behavior, and existing authority regressions.

## Stage 10 acceptance

Idle polling and authority execution overhead are reduced. Authority reads accept a known revision: when it matches the service revision, the response omits the checkpoint body, while omitted or `-1` still returns the full checkpoint. The client session caches the last parsed checkpoint and reparses or swaps it only when the revision or body changes, avoiding downloading and deserializing the whole save every 500 ms. Together with the stage 9 ruleset reuse, this lowers repeated overhead for large saves and mods.

Full validation passed: `./gradlew :tests:test` ran 1736 tests with 1706 passed and 30 skipped; `desktop:dist` and `:android:compileDebugKotlin` built; all three `./playtest-sim/run.sh` modes (embedded, real, and authority) passed, with the authority simulation additionally checking that a known revision omits the checkpoint body; service checks `go build ./...`, `go vet ./...`, `golangci-lint run ./...`, and `golangci-lint fmt --diff ./...` passed; the documentation build and 9684 internal-link checks passed. New SQLite protocol checks covered timeout readiness and authoritative rollback.

Remaining: real desktop/Android UI and complete-game acceptance, mobile background recovery, the production service, and very large save performance validation.

Validation commands:

```bash
./gradlew :tests:test desktop:dist :android:compileDebugKotlin
./playtest-sim/run.sh
./playtest-sim/run.sh real
./playtest-sim/run.sh authority
cd docs-vitepress && npm run docs:build && node scripts/check-docs-links.mjs .vitepress/dist
```

## Stage 11 acceptance

Authoritative turn synchronization is now a formal entry: new online simultaneous rooms enable “Authoritative turn synchronization” by default, and new-game setups cloned from an existing simultaneous game or the last saved setup migrate legacy protocol versions automatically; manually unchecking it still falls back to the legacy protocol. The simultaneous-turn UI drops “beta”, “experimental”, and “limited actions” wording along with matching error messages. The translation/UI audit filled a missing Chinese city-decision prompt and fixed `Invalid Player ID!` / `Could not load map!` keys that did not match the template.

Validation: `./gradlew :tests:test --tests 'com.unciv.logic.TranslationTests' --tests 'com.unciv.logic.multiplayer.AuthoritativeTurnClientTest'`. Covers default new-room setup migration and translation-template consistency.

## Stage 12 acceptance

Runnable acceptance flows were added for a complete game, real desktop UI, Android build smoke, and large-save benchmarks:

- Complete game: `./playtest-sim/run.sh fullgame` starts a small generated game through `GameStarter` (two human players plus AI), has two independent authoritative sessions submit readiness each turn through the real Go service, and reaches a Time victory on turn 4; final checkpoints are byte-identical and queues/local journals are empty.
- Real desktop UI: `./playtest-sim/run.sh ui` loads WorldScreen in a real LWJGL window against the real Go service, closes a real `AlertPopup` through a Stage click, selects and single-tap-moves a unit through map clicks, and advances the turn through the real `NextTurnButton` while a second player readies. It passed under the display/Xvfb environment and writes `logs/ui-report.md`.
- Android: `./playtest-sim/run-android.sh` builds the debug APK and verifies package/launcher metadata (~33.6 MB), then installs, launches, and checks process/resumed activity when an online adb device is present. This environment had no online emulator/device, so only build and manifest acceptance ran; real-device interaction still needs separate acceptance.
- Large-save benchmark: `./playtest-sim/run-benchmark.sh "--players 8 --size huge --turns 4 --runs 3"` on a generated 4,921-tile, 8-city, 50-unit game measured: 354,736 bytes checkpoint JSON, 35,972 bytes compressed save, 612 bytes preview; 65.32 ms median compressed-save parsing, 37.26 ms median authority execution of one rename intent (including the isolated copy), and 45.52 ms median execute-plus-publish serialization; idle polling omits the 354,736-byte checkpoint body when the known revision matches. These are development-benchmark numbers on the current 32-thread machine with JDK 17.0.21.1, not a CI gate.

Validation: all scripts above ran, plus `./gradlew :tests:test desktop:dist :android:assembleDebug` and the documentation build/link checks. Real Android devices, mobile background recovery, the production service, and long large-save games still need external acceptance.
