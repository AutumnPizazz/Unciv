package com.unciv.logic.multiplayer

import com.unciv.logic.GameInfo
import com.unciv.logic.files.UncivFiles
import com.unciv.logic.multiplayer.storage.FileStorageConflictException
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.utils.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One serial HTTP pump per client. Ordinary clients only observe published checkpoints. Even the
 * lease holder never exposes its speculative execution copy before the service commits it.
 */
class AuthoritativeTurnSession(
    private val gameId: String,
    private val playerId: String,
    private val server: MultiplayerServer,
    private val outbox: AuthoritativeTurnOutbox
) {
    private val mutex = Mutex()
    private var outcomeCursor = outbox.lastObservedSequence()
    private val observedOutcomes = ArrayList<TurnIntentOutcome>()
    private var lease: String? = null
    private var revision = -1L

    fun submit(intent: TurnIntent): TurnIntent = outbox.enqueue(intent)

    /** A bounded pass lets the caller control polling, cancellation, and main-thread UI updates. */
    suspend fun synchronize(): Update = mutex.withLock {
        for (intent in outbox.pending()) server.submitTurnIntent(gameId, intent)
        val outcomes = observedOutcomes
        var state = observe(outcomes)
        for (attempt in 0 until 16) {
            val entry = state.pending.firstOrNull() ?: break
            val checkpoint = UncivFiles.gameInfoFromString(state.content)
            if (checkpoint.civilizations.none { it.playerId == playerId && it.isHuman() && !it.isSpectator && it.isAlive() }) break
            if (lease == null) lease = server.acquireAuthorityLease(gameId)
            val token = lease ?: break
            val result = try {
                AuthoritativeTurnExecutor.execute(checkpoint, entry.playerId, entry.intent)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.error("Authority action failed (request ${entry.intent.requestId}, type ${entry.intent.type})", ex)
                // The execution copy is discarded; publish a visible refusal so the queue stays usable.
                TurnIntentExecution(checkpoint, false, "The action failed during execution")
            }
            try {
                // Execution might take longer than a lease; never revive one which has expired.
                server.renewAuthorityLease(gameId, token)
                server.publishAuthority(gameId, TurnCheckpointPublication(
                    token, state.revision, entry.sequence, result.accepted, result.reason,
                    if (result.accepted) UncivFiles.gameInfoToString(result.gameInfo, forceZip = true) else "",
                    if (result.accepted) UncivFiles.gameInfoToString(result.gameInfo.asPreview()) else ""
                ))
            } catch (_: FileStorageConflictException) {
                lease = null
                state = observe(outcomes)
                break
            }
            state = observe(outcomes)
        }
        val confirmed = UncivFiles.gameInfoFromString(state.content)
        confirmed.authoritativeRevision = state.revision
        val update = Update(confirmed, state.revision, outcomes.toList())
        outcomes.clear()
        update
    }

    private suspend fun observe(outcomes: ArrayList<TurnIntentOutcome>): AuthoritativeTurnState {
        val state = server.downloadAuthorityState(gameId, outcomeCursor)
        check(state.revision >= revision) { "Authority checkpoint revision went backwards" }
        revision = state.revision
        for (outcome in state.outcomes) {
            check(outcome.sequence > outcomeCursor) { "Authority outcomes must be strictly ordered" }
            if (outcome.playerId == playerId) outbox.confirm(outcome)
            outcomes.add(outcome)
            outbox.advanceCursor(outcome.sequence)
            outcomeCursor = outcome.sequence
        }
        return state
    }

    suspend fun releaseLease() = mutex.withLock {
        val token = lease ?: return@withLock
        server.releaseAuthorityLease(gameId, token)
        lease = null
    }

    data class Update(val gameInfo: GameInfo, val revision: Long, val outcomes: List<TurnIntentOutcome>)
}
