package com.unciv.logic.multiplayer

import com.unciv.logic.GameInfo
import com.unciv.logic.files.UncivFiles
import com.unciv.logic.multiplayer.storage.AuthorityIntentRejectedException
import com.unciv.logic.multiplayer.storage.FileStorageConflictException
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.utils.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One ordered batch fetched from the authority feed; applying it mutates the client's local state. */
data class FetchedAuthorityState(
    val revision: Long,
    val checkpointSequence: Long,
    val entries: List<TurnIntentEntry>,
    val replacement: GameInfo?,
    val uploadFailures: List<String>
)

data class AuthoritativeUpdate(
    val gameInfo: GameInfo,
    val revision: Long,
    val replaced: Boolean,
    val failures: List<String>,
    val appliedCount: Int,
    val canSettleLocally: Boolean
)

/**
 * v4 authoritative session: the server orders small intents; every client applies them deterministically
 * to the same local GameInfo. Full checkpoints are fetched only when the server revision advances
 * (turn boundary or rollback/repair), never per ordinary action.
 */
class AuthoritativeTurnSession(
    private val gameId: String,
    private val playerId: String,
    private val server: MultiplayerServer,
    private val outbox: AuthoritativeTurnOutbox,
    initialGameInfo: GameInfo? = null
) {
    private val mutex = Mutex()
    private var revision = initialGameInfo?.authoritativeRevision ?: -1L
    private var sequence = initialGameInfo?.authoritativeSequence ?: 0L
    private var gameInfo: GameInfo? = initialGameInfo
    private var resyncRequested = false

    fun submit(intent: TurnIntent): TurnIntent = outbox.enqueue(intent)

    /** Uploads pending intents, settles the turn when this client wins the lease, and fetches new intents. */
    suspend fun fetch(): FetchedAuthorityState = mutex.withLock {
        val uploadFailures = uploadPending()
        trySettleIfReady()
        val knownRevision = if (resyncRequested) -1L else revision
        val state = server.downloadAuthorityState(gameId, sequence, knownRevision)
        check(state.revision >= revision) { "Authority checkpoint revision went backwards" }
        var replacement: GameInfo? = null
        var entries: List<TurnIntentEntry> = emptyList()
        if (state.content.isNotEmpty()) {
            val parsed = UncivFiles.gameInfoFromString(state.content)
            parsed.authoritativeRevision = state.revision
            parsed.authoritativeSequence = state.checkpointSequence
            val local = gameInfo
            val sameInitialBaseline = local != null && revision < 0 && !resyncRequested &&
                local.gameId == parsed.gameId && local.turns == parsed.turns
            if (local == null || resyncRequested || !sameInitialBaseline)
                replacement = parsed
            else
                entries = state.intents
        } else {
            if (gameInfo == null) error("Authority state did not include a checkpoint")
            entries = state.intents
        }
        FetchedAuthorityState(
            revision = state.revision,
            checkpointSequence = state.checkpointSequence,
            entries = entries.filter { it.sequence > sequence && it.sequence > state.checkpointSequence },
            replacement = replacement,
            uploadFailures = uploadFailures
        )
    }

    /** Applies fetched entries on the caller's thread (GL thread for the real game). */
    fun apply(fetched: FetchedAuthorityState): AuthoritativeUpdate {
        val failures = ArrayList(fetched.uploadFailures)
        var target = gameInfo
        if (fetched.replacement != null) {
            target = fetched.replacement
            gameInfo = target
            revision = fetched.revision
            sequence = fetched.checkpointSequence
            resyncRequested = false
            target.authoritativeRevision = revision
            target.authoritativeSequence = sequence
            return AuthoritativeUpdate(target, revision, replaced = true, failures = failures, appliedCount = 0,
                canSettleLocally = canSettleLocally(target))
        }
        target = target ?: error("Authority client has no local game state")
        revision = fetched.revision
        if (sequence < fetched.checkpointSequence) sequence = fetched.checkpointSequence
        var appliedCount = 0
        for (entry in fetched.entries) {
            if (entry.sequence <= sequence) continue
            val result = try {
                AuthoritativeTurnExecutor.executeInPlace(target, entry.playerId, entry.intent)
            } catch (ex: Exception) {
                Log.error("Authority intent execution failed (request ${entry.intent.requestId}, type ${entry.intent.type})", ex)
                resyncRequested = true
                if (entry.playerId == playerId) {
                    outbox.confirm(entry.intent.requestId)
                    failures.add("The action failed during execution")
                }
                break
            }
            if (entry.playerId == playerId) {
                outbox.confirm(entry.intent.requestId)
                if (!result.accepted) failures.add(result.reason)
            }
            sequence = entry.sequence
            appliedCount++
        }
        target.authoritativeRevision = revision
        target.authoritativeSequence = sequence
        return AuthoritativeUpdate(target, revision, replaced = false, failures = failures,
            appliedCount = appliedCount, canSettleLocally = !resyncRequested && canSettleLocally(target))
    }

    /** Convenience for tests and background callers without a UI thread split. */
    suspend fun synchronize(): AuthoritativeUpdate {
        val first = apply(fetch())
        if (first.replaced || !first.canSettleLocally) return first
        return apply(fetch())
    }

    private fun canSettleLocally(game: GameInfo): Boolean {
        val active = game.civilizations.filter { it.isHuman() && !it.isSpectator && it.isAlive() }
        return active.isNotEmpty() && active.all { it.civID in game.playersFinishedThisTurn }
    }

    private suspend fun uploadPending(): List<String> {
        val failures = ArrayList<String>()
        for (intent in outbox.pending()) {
            try {
                server.submitTurnIntent(gameId, intent)
            } catch (ex: AuthorityIntentRejectedException) {
                outbox.confirm(intent.requestId)
                failures.add(ex.serverMessage)
            }
        }
        return failures
    }

    private suspend fun trySettleIfReady(): Boolean {
        val local = gameInfo ?: return false
        if (resyncRequested || !canSettleLocally(local)) return false
        val lease = try {
            server.acquireAuthorityLease(gameId)
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: FileStorageConflictException) {
            return false
        } catch (ex: Exception) {
            Log.debug("Could not acquire authority turn lease: %s", ex.message)
            return false
        } ?: return false
        var published = false
        try {
            val working = AuthoritativeTurnExecutor.settleTurn(local)
            val content = UncivFiles.gameInfoToString(working, forceZip = true, updateChecksum = true)
            val preview = UncivFiles.gameInfoToString(working.asPreview())
            server.publishAuthority(gameId, TurnCheckpointPublication(lease, revision, sequence, content, preview))
            published = true
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: FileStorageConflictException) {
            return false
        } catch (ex: Exception) {
            Log.error("Could not settle the authoritative turn", ex)
            return false
        } finally {
            if (!published) {
                try {
                    server.releaseAuthorityLease(gameId, lease)
                } catch (_: Exception) {
                    // The lease expiry still fences stale settlement attempts.
                }
            }
        }
        return true
    }
}
