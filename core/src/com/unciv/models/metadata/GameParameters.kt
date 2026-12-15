package com.unciv.models.metadata

import com.unciv.logic.IsPartOfGameInfoSerialization
import com.unciv.logic.civilization.PlayerType
import com.unciv.models.ruleset.Speed

class GameParameters : IsPartOfGameInfoSerialization { // Default values are the default new game
    var difficulty = "Prince"
    var speed: String = Speed.DEFAULT // Not an instance of class Speed

    var randomNumberOfPlayers = false
    var minNumberOfPlayers = 3
    var maxNumberOfPlayers = 3
    var players = ArrayList<Player>().apply {
        add(Player(playerType = PlayerType.Human))
        repeat(3) { add(Player()) }
    }
    var randomNumberOfCityStates = false
    var minNumberOfCityStates = 6
    var maxNumberOfCityStates = 6
    var numberOfCityStates = 6

    var enableRandomNationsPool = false
    var randomNationsPool = arrayListOf<String>()

    var noCityRazing = false
    var noBarbarians = false
    var ragingBarbarians = false
    var oneCityChallenge = false
    var godMode = false
    var nuclearWeaponsEnabled = true
    var espionageEnabled = false
    var noStartBias = false
    var shufflePlayerOrder = false
    var allowDuplicateCivs = false

    var victoryTypes: ArrayList<String> = arrayListOf()
    var startingEra = "Ancient era"

    @Deprecated("Since 4.21.0, use showCivilizationStats")
    var showVictoryStats = true
    // TODO: remove nullable after migration
    var showCivilizationStats: Boolean? = null
        get() = field ?: showVictoryStats
        set(value) {
            field = value
            if (value != null)
                showVictoryStats = value
        }
    var showDemographics = false
    var showRankings = true
    var showCharts = true
    var hideOtherCivilizationStats = false
    var showAdditionalRankingTypes = false

    // Multiplayer parameters
    var isOnlineMultiplayer = false
    var multiplayerServerUrl: String? = null
    var anyoneCanSpectate = true
    /** After this amount of minutes, anyone can choose to 'skip turn' of the current player to keep the game going */
    var minutesUntilSkipTurn = 60 * 24
    /** Initial players' timer to play before they can be forced to resign permanently*/
    var minutesUntilForceResign = 3 * 24 * 60
    /** Time a player recover on their timer before they can be forced to resign. Time isn't added if the player get their turn skipped*/
    var minutesRecoveredPerTurn = 60 * 24

    /** If true, this online game uses the simultaneous-turn operation protocol. */
    var simultaneousTurns = false
    /** Explicit opt-in while authority actions are migrated. Zero identifies the existing protocol. */
    var authoritativeTurnsVersion = 0
    /** Minutes a simultaneous turn waits for a human player before settling without them. 0 = wait forever. */
    var simultaneousTurnTimeoutMinutes = 5
    /** Polling interval in seconds for simultaneous-style multiplayer. 0 = disabled (classic sequential turns). */
    var pollingIntervalSeconds = 0

    /** Turn number at which a restart vote can be initiated in online multiplayer. 0 = disabled. */
    var restartVoteTurn = 0
    /** Timeout in minutes for a restart vote; players who didn't vote by then count as agreeing. */
    var restartVoteTimeoutMinutes = 24 * 60

    /** If true, only clients with the same game version as the host can join this multiplayer game. */
    var requireSameVersion = false

    /** If true, players cannot quit and reload the game to redo their turn: the client keeps a local
     *  snapshot of the turn's progress and resumes from it instead of the server's turn-start state. */
    var forbidReload = false
    /** Version string of the host that created this game. Set automatically by GameStarter. */
    var hostVersion: String? = null

    var baseRuleset: String = BaseRuleset.Civ_V_GnK.fullName
    var mods = LinkedHashSet<String>()

    var maxTurns = 500

    var acceptedModCheckErrors = ""

    fun clone(): GameParameters {
        val parameters = GameParameters()
        parameters.difficulty = difficulty
        parameters.speed = speed
        parameters.randomNumberOfPlayers = randomNumberOfPlayers
        parameters.minNumberOfPlayers = minNumberOfPlayers
        parameters.maxNumberOfPlayers = maxNumberOfPlayers
        parameters.players = ArrayList(players)
        parameters.randomNumberOfCityStates = randomNumberOfCityStates
        parameters.minNumberOfCityStates = minNumberOfCityStates
        parameters.maxNumberOfCityStates = maxNumberOfCityStates
        parameters.numberOfCityStates = numberOfCityStates
        parameters.enableRandomNationsPool = enableRandomNationsPool
        parameters.randomNationsPool = ArrayList(randomNationsPool)
        parameters.noCityRazing = noCityRazing
        parameters.noBarbarians = noBarbarians
        parameters.ragingBarbarians = ragingBarbarians
        parameters.oneCityChallenge = oneCityChallenge
        // godMode intentionally reset on clone
        parameters.nuclearWeaponsEnabled = nuclearWeaponsEnabled
        parameters.espionageEnabled = espionageEnabled
        parameters.noStartBias = noStartBias
        parameters.shufflePlayerOrder = shufflePlayerOrder
        parameters.victoryTypes = ArrayList(victoryTypes)
        parameters.startingEra = startingEra
        parameters.showCivilizationStats = showCivilizationStats
        parameters.showDemographics = showDemographics
        parameters.showRankings = showRankings
        parameters.showCharts = showCharts
        parameters.hideOtherCivilizationStats = hideOtherCivilizationStats
        parameters.showAdditionalRankingTypes = showAdditionalRankingTypes
        parameters.isOnlineMultiplayer = isOnlineMultiplayer
        parameters.multiplayerServerUrl = multiplayerServerUrl
        parameters.anyoneCanSpectate = anyoneCanSpectate
        parameters.minutesUntilSkipTurn = minutesUntilSkipTurn
        parameters.minutesUntilForceResign = minutesUntilForceResign
        parameters.minutesRecoveredPerTurn = minutesRecoveredPerTurn
        parameters.pollingIntervalSeconds = pollingIntervalSeconds
        parameters.simultaneousTurns = simultaneousTurns
        parameters.authoritativeTurnsVersion = authoritativeTurnsVersion
        parameters.simultaneousTurnTimeoutMinutes = simultaneousTurnTimeoutMinutes
        parameters.requireSameVersion = requireSameVersion
        parameters.forbidReload = forbidReload
        parameters.hostVersion = hostVersion
        parameters.restartVoteTurn = restartVoteTurn
        parameters.restartVoteTimeoutMinutes = restartVoteTimeoutMinutes
        parameters.baseRuleset = baseRuleset
        parameters.mods = LinkedHashSet(mods)
        parameters.maxTurns = maxTurns
        parameters.acceptedModCheckErrors = acceptedModCheckErrors
        return parameters
    }

    // For debugging and GameStarter console output
    override fun toString() = sequence {
            yield("$difficulty $speed $startingEra")
            yield("${players.count { it.playerType == PlayerType.Human }} ${PlayerType.Human}")
            yield("${players.count { it.playerType == PlayerType.AI }} ${PlayerType.AI}")
            if (randomNumberOfPlayers) yield("Random number of Players: $minNumberOfPlayers..$maxNumberOfPlayers")
            if (randomNumberOfCityStates) yield("Random number of City-States: $minNumberOfCityStates..$maxNumberOfCityStates")
            else yield("$numberOfCityStates CS")
            if (isOnlineMultiplayer) yield("Online Multiplayer")
            if (noBarbarians) yield("No barbs")
            if (ragingBarbarians) yield("Raging barbs")
            if (oneCityChallenge) yield("OCC")
            if (!nuclearWeaponsEnabled) yield("No nukes")
            if (godMode) yield("God mode")
            yield("Enabled Victories: " + victoryTypes.joinToString())
            yield(baseRuleset)
            yield(if (mods.isEmpty()) "no mods" else mods.joinToString(",", "mods=(", ")", 6) )
        }.joinToString(prefix = "(", postfix = ")")

    /** Get all mods including base
     *
     *  The returned Set is ordered base first, then in the order they are stored in a save.
     *  This creates a fresh instance, and the caller is allowed to mutate it.
     */
    fun getModsAndBaseRuleset() =
        LinkedHashSet<String>(mods.size + 1).apply {
            add(baseRuleset)
            addAll(mods)
        }

    companion object {
        /**
         * Whether players may create games using the simultaneous-turn protocol.
         * Re-exposed as a beta option; games already created with [simultaneousTurns] keep running
         * through the simultaneous code path either way.
         */
        const val SIMULTANEOUS_TURNS_ENABLED = true
    }
}
