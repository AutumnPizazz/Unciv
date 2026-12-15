package com.unciv.logic.multiplayer

import com.unciv.Constants
import com.unciv.json.json
import com.unciv.logic.GameInfo
import com.unciv.logic.automation.unit.RoadToAutomation
import com.unciv.logic.battle.AttackableTile
import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.TargetHelper
import com.unciv.logic.map.MapPathing
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.PossibleUpgrade
import com.unciv.logic.map.mapunit.actions.UnitActions
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.INonPerpetualConstruction
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.stats.Stat
import com.unciv.view.GameView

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
            "unit.disband" -> {
                if (unit == null || unit.isDestroyed || !unit.hasMovement()) return rejected("The unit is no longer there")
                unit.disband()
                civ.updateStatsForNextTurn()
            }
            "unit.resetAction" -> {
                if (unit == null || unit.isDestroyed) return rejected("The unit is no longer there")
                unit.action = null
            }
            "unit.improvement" -> {
                if (unit == null || unit.isDestroyed || !unit.hasMovement()) return rejected("The unit is no longer there")
                val tile = unit.currentTile
                val improvement = working.ruleset.tileImprovements[intent.name] ?: return rejected("This improvement cannot be built there")
                if (improvement.name == Constants.cancelImprovementOrder || tile.isCityCenter() || tile.isMarkedForCreatesOneImprovement() ||
                    tile.improvementInProgress == improvement.name || !unit.canBuildImprovement(improvement))
                    return rejected("This improvement cannot be built there")
                val gameContext = GameContext(civInfo = civ, unit = unit, tile = tile)
                if (!tile.improvementFunctions.canBuildImprovement(improvement, gameContext))
                    return rejected("This improvement cannot be built there")
                val queued = when {
                    intent.names.isEmpty() -> null
                    intent.names.size > 1 -> return rejected("This improvement cannot be built there")
                    else -> working.ruleset.tileImprovements[intent.names.first()]
                        ?: return rejected("This improvement cannot be built there")
                }
                if (queued != null && (queued.name == improvement.name || queued.name == Constants.cancelImprovementOrder ||
                    queued.turnsToBuild == -1 || !unit.canBuildImprovement(queued)))
                    return rejected("This improvement cannot be built there")
                tile.startWorkingOnImprovement(improvement, civ, unit)
                if (queued != null) tile.queueImprovement(queued, civ, unit)
                unit.action = null
            }
            "unit.stopImprovement" -> {
                if (unit == null || unit.isDestroyed) return rejected("The unit is no longer there")
                if (unit.currentTile.isMarkedForCreatesOneImprovement()) return rejected("This improvement cannot be cancelled")
                unit.currentTile.stopWorkingOnImprovement()
            }
            "unit.road" -> {
                if (unit == null || unit.isDestroyed || !unit.hasUnique(UniqueType.BuildImprovements) ||
                    civ.tech.getBestRoadAvailable() == RoadStatus.None)
                    return rejected("This action is no longer available")
                val destination = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This action is no longer available")
                if (!MapPathing.isValidRoadPathTile(civ, destination) ||
                    (destination != unit.currentTile && MapPathing.getRoadPath(civ, unit.currentTile, destination) == null))
                    return rejected("This action is no longer available")
                unit.automatedRoadConnectionDestination = destination.position
                unit.action = Constants.connectRoadAction
                unit.automated = true
                val unitView = GameView(working, civ).getMapUnitView(unit)
                RoadToAutomation(civ).automateConnectRoad(unitView, emptySet())
            }
            "unit.swap" -> {
                if (unit == null || unit.isDestroyed) return rejected("The unit is no longer there")
                val destination = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("The unit cannot swap there")
                if (!unit.movement.canUnitSwapTo(destination)) return rejected("The unit cannot swap there")
                unit.movement.swapMoveToTile(destination, keepEscorting = intent.flag)
                if (unit.isExploring() || unit.isMoving()) unit.action = null
            }
            "unit.upgrade" -> {
                if (unit == null || unit.isDestroyed) return rejected("The unit is no longer there")
                if (intent.flag) {
                    val baseUnitName = unit.baseUnit.name
                    val plans = ArrayList<Pair<MapUnit, PossibleUpgrade>>()
                    for (candidate in civ.units.getCivUnits().toList()) {
                        if (candidate.isDestroyed || candidate.baseUnit.name != baseUnitName ||
                            !candidate.hasMovement() || candidate.currentTile.getOwner() != civ || candidate.isEmbarked()) continue
                        val possibleUpgrade = candidate.upgrade.getUpgradesOfKind(isSpecial = false)
                            .firstOrNull { it.upgradedUnit.name == intent.name } ?: continue
                        if (!candidate.upgrade.canPerformUpgrade(possibleUpgrade, isFree = false)) continue
                        plans.add(candidate to possibleUpgrade)
                    }
                    if (plans.isEmpty()) return rejected("This upgrade is no longer available")
                    if (civ.gold < plans.sumOf { it.second.goldCostOfUpgrade }) return rejected("This upgrade is no longer available")
                    val requiredResources = HashMap<String, Int>()
                    for ((_, possibleUpgrade) in plans)
                        for ((resourceName, amount) in possibleUpgrade.newResourceRequirements)
                            requiredResources[resourceName] = (requiredResources[resourceName] ?: 0) + amount
                    val availableResources = civ.getCivResourcesByName()
                    if (requiredResources.any { (resourceName, amount) -> (availableResources[resourceName] ?: 0) < amount })
                        return rejected("This upgrade is no longer available")
                    for ((candidate, possibleUpgrade) in plans)
                        candidate.upgrade.performUpgrade(possibleUpgrade, isFree = false)
                } else {
                    val possibleUpgrade = unit.upgrade.getUpgradesOfKind(isSpecial = false)
                        .firstOrNull { it.upgradedUnit.name == intent.name } ?: return rejected("This upgrade is no longer available")
                    if (!unit.upgrade.canPerformUpgrade(possibleUpgrade, isFree = false))
                        return rejected("This upgrade is no longer available")
                    unit.upgrade.performUpgrade(possibleUpgrade, isFree = false)
                }
            }
            "unit.promote" -> {
                if (unit == null || unit.isDestroyed || !unit.hasMovement() || unit.attacksThisTurn != 0)
                    return rejected("This promotion is no longer available")
                if (intent.names.isEmpty() || intent.names.distinct().size != intent.names.size)
                    return rejected("This promotion is no longer available")
                for (name in intent.names) {
                    val promotion = working.ruleset.unitPromotions[name] ?: return rejected("This promotion is no longer available")
                    if (unit.promotions.getAvailablePromotions().none { it.name == name })
                        return rejected("This promotion is no longer available")
                    if (!promotion.hasUnique(UniqueType.FreePromotion) &&
                        unit.promotions.XP < unit.promotions.xpForNextPromotion())
                        return rejected("This promotion is no longer available")
                    unit.promotions.addPromotion(name)
                }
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
    val supportedUnitActions = setOf(
        UnitActionType.FoundCity,
        UnitActionType.Skip,
        UnitActionType.Sleep,
        UnitActionType.SleepUntilHealed,
        UnitActionType.Fortify,
        UnitActionType.FortifyUntilHealed,
        UnitActionType.Guard,
        UnitActionType.StopMovement,
        UnitActionType.StopExploration,
        UnitActionType.StopAutomation,
        UnitActionType.EscortFormation,
        UnitActionType.StopEscortFormation,
        UnitActionType.SetUp,
        UnitActionType.Paradrop,
        UnitActionType.AirSweep,
        UnitActionType.Repair,
        UnitActionType.Upgrade,
        UnitActionType.Pillage,
        UnitActionType.CreateImprovement,
        UnitActionType.Transform
    )
}
