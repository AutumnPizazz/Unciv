package com.unciv.logic.multiplayer

import com.unciv.json.json
import com.unciv.logic.GameInfo
import com.unciv.logic.battle.AttackableTile
import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.TargetHelper
import com.unciv.logic.map.mapunit.actions.UnitActions
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.INonPerpetualConstruction
import com.unciv.models.stats.Stat

/** A player's intent. It contains identifiers and arguments, never client-computed game effects. */
data class TurnIntent(
    val requestId: String = "",
    val turn: Int = 0,
    val civId: String = "",
    val type: String = "",
    val unitId: Int = -1,
    val cityId: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val name: String = "",
    val index: Int = -1,
    val flag: Boolean = false,
    val names: ArrayList<String> = ArrayList()
)

/** Only the service supplies playerId and sequence; neither is trusted from an intent. */
data class TurnIntentEntry(
    val sequence: Long = 0,
    val playerId: String = "",
    val intent: TurnIntent = TurnIntent()
)

data class TurnIntentOutcome(
    val sequence: Long = 0,
    val requestId: String = "",
    val playerId: String = "",
    val accepted: Boolean = false,
    val reason: String = ""
)

/** Full save and queue cursor are published atomically; revision fences competing authorities. */
data class AuthoritativeTurnState(
    val revision: Long = 0,
    val processedSequence: Long = 0,
    val content: String = "",
    val pending: ArrayList<TurnIntentEntry> = ArrayList(),
    val outcomes: ArrayList<TurnIntentOutcome> = ArrayList()
)

data class TurnIntentExecution(val gameInfo: GameInfo, val accepted: Boolean, val reason: String = "")

data class TurnCheckpointPublication(
    val lease: String = "",
    val revision: Long = 0,
    val sequence: Long = 0,
    val accepted: Boolean = false,
    val reason: String = "",
    val content: String = "",
    val preview: String = ""
)

/** Executes exclusively on an isolated authoritative copy. Unexpected engine failures stay visible. */
object AuthoritativeTurnExecutor {
    fun execute(checkpoint: GameInfo, playerId: String, intent: TurnIntent): TurnIntentExecution {
        if (intent.turn != checkpoint.turns) return TurnIntentExecution(checkpoint, false, "This request belongs to a different turn")
        val sourceCiv = checkpoint.getCivilizationOrNull(intent.civId)
        if (sourceCiv == null || sourceCiv.playerId != playerId || !sourceCiv.isHuman() || sourceCiv.isSpectator || sourceCiv.isDefeated())
            return TurnIntentExecution(checkpoint, false, "You cannot control this civilization")
        if (sourceCiv.civID in checkpoint.playersFinishedThisTurn)
            return TurnIntentExecution(checkpoint, false, "You have already finished this turn")
        val working = copy(checkpoint)
        val civ = working.getCivilization(intent.civId)
        val unit = civ.units.getUnitById(intent.unitId)
        val city = civ.cities.firstOrNull { it.id == intent.cityId }
        fun rejected(reason: String) = TurnIntentExecution(checkpoint, false, reason)
        when (intent.type) {
            "unit.rename" -> {
                if (unit == null || intent.name.length > 64) return TurnIntentExecution(checkpoint, false, "The unit is no longer there")
                unit.instanceName = intent.name.ifEmpty { null }
            }
            "unit.move" -> {
                if (unit == null || unit.isDestroyed) return TurnIntentExecution(checkpoint, false, "The unit is no longer there")
                val destination = working.tileMap.getOrNull(intent.x, intent.y)
                if (destination == null || !unit.hasMovement() || !unit.movement.canMoveTo(destination) || !unit.movement.canReach(destination))
                    return TurnIntentExecution(checkpoint, false, "The unit cannot move there")
                unit.movement.headTowards(destination)
                if (unit.currentTile != destination)
                    unit.action = "moveTo ${intent.x},${intent.y}"
                else unit.action = null
            }
            "city.purchase" -> {
                val stat = Stat.entries.firstOrNull { it.name == intent.names.firstOrNull() }
                val construction = (working.ruleset.units[intent.name] ?: working.ruleset.buildings[intent.name]) as? INonPerpetualConstruction
                if (city == null || stat == null || construction == null) return rejected("This construction cannot be purchased")
                val cost = construction.getStatBuyCost(city, stat) ?: return rejected("This construction cannot be purchased")
                if (!city.cityConstructions.isConstructionPurchaseAllowed(construction, stat, cost))
                    return rejected("This construction cannot be purchased")
                if (intent.index != -1 && city.cityConstructions.constructionQueue.getOrNull(intent.index) != intent.name)
                    return rejected("This construction cannot be purchased")
                if (!city.cityConstructions.purchaseConstruction(construction, intent.index, false, stat))
                    return rejected("This construction cannot be purchased")
            }
            "unit.action" -> {
                if (unit == null) return rejected("The unit is no longer there")
                val type = UnitActionType.entries.firstOrNull { it.name == intent.name }
                if (type == null || type !in supportedUnitActions) return rejected("This action is not supported in simultaneous turns")
                val action = UnitActions.getUnitActions(unit, type).firstOrNull {
                    it.action != null && (intent.names.isEmpty() || it.id == intent.names.first())
                }?.action ?: return rejected("This action is no longer available")
                action.invoke()
            }
            "unit.attack", "city.attack" -> {
                val target = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This action is no longer available")
                if (intent.type == "unit.attack") {
                    if (unit == null || !unit.canAttack()) return rejected("The unit is no longer there")
                    val attack = TargetHelper.getAttackableEnemies(unit, unit.movement.getDistanceToTiles()).firstOrNull { it.tileToAttack == target }
                        ?: return rejected("This action is no longer available")
                    if (!Battle.movePreparingAttack(MapUnitCombatant(unit), attack)) return rejected("This action is no longer available")
                    Battle.attackOrNuke(MapUnitCombatant(unit), attack)
                } else {
                    if (city == null) return rejected("This action is no longer available")
                    if (TargetHelper.getBombardableTiles(city).none { it == target }) return rejected("This action is no longer available")
                    Battle.attackOrNuke(CityCombatant(city), AttackableTile(city.getCenterTile(), target, 0f, null))
                }
            }
            "city.queue" -> {
                val construction = working.ruleset.units[intent.name] ?: working.ruleset.buildings[intent.name]
                if (city == null || construction == null || !construction.isBuildable(city.cityConstructions) ||
                    !city.cityConstructions.canAddToQueue(construction)) return rejected("This construction is no longer available")
                city.cityConstructions.addToQueue(intent.name)
            }
            "tech.choose" -> {
                val available = civ.tech.researchedTechnologies.mapTo(HashSet()) { it.name }
                if (intent.names.isEmpty() || intent.names.distinct().size != intent.names.size)
                    return rejected("This technology is no longer available")
                for (name in intent.names) {
                    val technology = working.ruleset.technologies[name] ?: return rejected("This technology is no longer available")
                    if (civ.tech.isUnresearchable(technology) || !available.containsAll(technology.prerequisites) || civ.tech.isResearched(name) && !technology.isContinuallyResearchable())
                        return rejected("This technology is no longer available")
                    available.add(name)
                }
                civ.tech.techsToResearch = ArrayList(intent.names)
                civ.tech.updateResearchProgress()
            }
            "tech.free" -> {
                if (intent.name !in working.ruleset.technologies || civ.tech.freeTechs <= 0 || !civ.tech.canBeResearched(intent.name))
                    return rejected("This technology is no longer available")
                civ.tech.getFreeTechnology(intent.name)
            }
            "policy.adopt" -> {
                val policy = working.ruleset.policies[intent.name]
                if (policy == null || !civ.policies.canAdoptPolicy() || !civ.policies.isAdoptable(policy))
                    return rejected("This policy is no longer available")
                civ.policies.adopt(policy)
            }
            "turn.ready" -> {
                working.playersFinishedThisTurn.add(civ.civID)
                if (working.civilizations.filter { it.isHuman() && !it.isSpectator && it.isAlive() }
                        .all { it.civID in working.playersFinishedThisTurn })
                    working.nextTurnPolling()
            }
            else -> return TurnIntentExecution(checkpoint, false, "This action is not supported in simultaneous turns")
        }
        working.isExecutingAuthoritativeTurn = false
        return TurnIntentExecution(working, true)
    }

    fun copy(source: GameInfo): GameInfo {
        // GameInfo.clone() shares mutable values (including parameters and neutral roads).
        // Use the save boundary so rejected execution cannot leak state through shared references.
        val copy = json().fromJson(GameInfo::class.java, json().toJson(source))
        copy.isExecutingAuthoritativeTurn = true
        copy.setTransients()
        return copy
    }

    /** Actions whose callbacks complete synchronously and need no local picker or confirmation. */
    val supportedUnitActions = setOf(UnitActionType.FoundCity, UnitActionType.Skip)
}
