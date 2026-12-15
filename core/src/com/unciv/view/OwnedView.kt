package com.unciv.view

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.multiplayer.TurnIntent
import yairm210.purity.annotations.Readonly

/** Base class for [GameBasedView]s that represent something owned by a specific civ (a city, a unit, a spy, etc). */
abstract class OwnedView<T>(wrapped: T, viewer: Civilization, spectatorMode: Boolean = false, gameView: GameView) :
    GameBasedView<T>(wrapped, viewer, spectatorMode, gameView) {
    @Readonly internal abstract fun owner(): Civilization

    @Readonly fun isOwnedByViewer(): Boolean = owner() === viewer

    /** Null uses the local engine. Authority mode always consumes the call, including a refusal. */
    protected fun submitAuthorityIntent(intent: TurnIntent): Boolean? {
        val gameInfo = viewer.gameInfo
        if (!gameInfo.isAuthoritativeTurnsClient()) return null
        if (spectatorMode || viewer.isSpectator || !isOwnedByViewer() || intent.civId != viewer.civID) return false
        val submit = gameInfo.authoritativeIntentSink ?: return false
        return submit(intent.copy(turn = gameInfo.turns))
    }
}
