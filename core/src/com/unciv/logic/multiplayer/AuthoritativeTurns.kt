package com.unciv.logic.multiplayer

import com.unciv.Constants
import com.unciv.json.json
import com.unciv.logic.GameInfo
import com.unciv.logic.automation.unit.RoadToAutomation
import com.unciv.logic.battle.AirInterception
import com.unciv.logic.battle.AttackableTile
import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.BattleUnitCapture
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.battle.MapUnitCombatant
import com.unciv.logic.battle.Nuke
import com.unciv.logic.battle.TargetHelper
import com.unciv.logic.city.City
import com.unciv.logic.city.CityFocus
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.MapPathing
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.mapunit.PossibleUpgrade
import com.unciv.logic.map.mapunit.actions.UnitActions
import com.unciv.logic.map.mapunit.movement.UnitMovement
import com.unciv.logic.civilization.AlertType
import com.unciv.logic.civilization.CivFlags
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.CivilopediaAction
import com.unciv.logic.civilization.DiplomacyAction
import com.unciv.logic.civilization.LocationAction
import com.unciv.logic.civilization.NotificationCategory
import com.unciv.logic.civilization.NotificationIcon
import com.unciv.logic.civilization.PopupAlert
import com.unciv.logic.civilization.diplomacy.DeclareWarReason
import com.unciv.logic.civilization.diplomacy.Demand
import com.unciv.logic.civilization.diplomacy.DiplomacyFlags
import com.unciv.logic.civilization.diplomacy.DiplomaticModifiers
import com.unciv.logic.civilization.diplomacy.WarType
import com.unciv.logic.civilization.managers.ReligionState
import com.unciv.logic.map.tile.RoadStatus
import com.unciv.logic.map.tile.Tile
import com.unciv.logic.trade.Trade
import com.unciv.logic.trade.TradeEvaluation
import com.unciv.logic.trade.TradeLogic
import com.unciv.logic.trade.TradeOffer
import com.unciv.logic.trade.TradeOfferType
import com.unciv.logic.trade.TradeRequest
import com.unciv.models.Counter
import com.unciv.models.SpyAction
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.Belief
import com.unciv.models.ruleset.BeliefType
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.Event
import com.unciv.models.ruleset.Building.BuildingType
import com.unciv.models.ruleset.IConstruction
import com.unciv.models.ruleset.INonPerpetualConstruction
import com.unciv.models.ruleset.PerpetualConstruction
import com.unciv.models.ruleset.tile.ResourceType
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
    val names: ArrayList<String> = ArrayList(),
    val unitIds: ArrayList<Int> = ArrayList(),
    val value: String = "",
    val trade: Trade? = null,
    /** Server-generated timeout readiness; ignored by rule validation. */
    val timeout: Boolean = false
)

/** Only the service supplies playerId and sequence; neither is trusted from an intent. */
data class TurnIntentEntry(
    val sequence: Long = 0,
    val playerId: String = "",
    val intent: TurnIntent = TurnIntent()
)

/** Ordered intent feed for one current turn; the checkpoint content changes only at turn boundaries. */
data class AuthoritativeTurnState(
    val revision: Long = 0,
    val turn: Int = 0,
    val checkpointSequence: Long = 0,
    val latestSequence: Long = 0,
    val content: String = "",
    val intents: ArrayList<TurnIntentEntry> = ArrayList(),
    val readyPlayers: ArrayList<String> = ArrayList(),
    val canSettle: Boolean = false
)

data class TurnIntentExecution(val gameInfo: GameInfo, val accepted: Boolean, val reason: String = "")

data class TurnCheckpointPublication(
    val lease: String = "",
    val revision: Long = 0,
    val sequence: Long = 0,
    val content: String = "",
    val preview: String = ""
)

/** Executes exclusively on an isolated authoritative copy. Unexpected engine failures stay visible. */
object AuthoritativeTurnExecutor {
    /** Isolated-copy entry used by tests and settlement helpers. */
    fun execute(checkpoint: GameInfo, playerId: String, intent: TurnIntent): TurnIntentExecution {
        val working = copy(checkpoint)
        val result = executeInternal(working, playerId, intent)
        working.isExecutingAuthoritativeTurn = false
        return if (result.accepted) result else TurnIntentExecution(checkpoint, false, result.reason)
    }

    /** Deterministic client entry: apply one ordered intent directly to the live local state. */
    fun executeInPlace(gameInfo: GameInfo, playerId: String, intent: TurnIntent): TurnIntentExecution {
        val previous = gameInfo.isExecutingAuthoritativeTurn
        gameInfo.isExecutingAuthoritativeTurn = true
        try {
            return executeInternal(gameInfo, playerId, intent)
        } finally {
            gameInfo.isExecutingAuthoritativeTurn = previous
        }
    }

    /** Turn-boundary settlement: AI and turn transitions run once on an isolated copy. */
    fun settleTurn(checkpoint: GameInfo): GameInfo {
        val working = copy(checkpoint)
        working.nextTurnPolling()
        working.isExecutingAuthoritativeTurn = false
        return working
    }

    private fun executeInternal(working: GameInfo, playerId: String, intent: TurnIntent): TurnIntentExecution {
        if (intent.turn != working.turns) return TurnIntentExecution(working, false, "This request belongs to a different turn")
        val sourceCiv = working.getCivilizationOrNull(intent.civId)
        if (sourceCiv == null || sourceCiv.playerId != playerId || !sourceCiv.isHuman() || sourceCiv.isSpectator || sourceCiv.isDefeated())
            return TurnIntentExecution(working, false, "You cannot control this civilization")
        if (sourceCiv.civID in working.playersFinishedThisTurn)
            return TurnIntentExecution(working, false, "You have already finished this turn")
        val civ = working.getCivilization(intent.civId)
        val unit = civ.units.getUnitById(intent.unitId)
        val city = civ.cities.firstOrNull { it.id == intent.cityId }
        fun rejected(reason: String) = TurnIntentExecution(working, false, reason)
        fun resolveConstruction(name: String): IConstruction? =
            working.ruleset.buildings[name] ?: working.ruleset.units[name]
                ?: PerpetualConstruction.getConstruction(name, working.ruleset)
        fun canClaimTile(city: City, tile: Tile): Boolean {
            val owningCity = tile.getCity() ?: return false
            if (owningCity.civ != city.civ || owningCity === city || tile.isCityCenter()) return false
            if (city.expansion.isFirstRingTile(tile) || owningCity.expansion.isFirstRingTile(tile)) return false
            if (!city.expansion.isWithinClaimRange(tile) || !owningCity.expansion.isWithinClaimRange(tile)) return false
            if (tile.improvementCreatedByCreatesOneImprovement != null) return false
            if (!working.ruleset.modOptions.hasUnique(UniqueType.AllowTileClaim)) return false
            return tile.neighbors.any { it.getCity() === city }
        }
        fun purchaseTile(city: City, tile: Tile): Boolean {
            if (!city.expansion.canBuyTile(tile)) return false
            if (!working.gameParameters.godMode && civ.gold < city.expansion.getGoldCostOfTile(tile)) return false
            city.expansion.buyTile(tile)
            return true
        }
        when (intent.type) {
            "unit.rename" -> {
                if (unit == null || intent.name.length > 64) return TurnIntentExecution(working, false, "The unit is no longer there")
                unit.instanceName = intent.name.ifEmpty { null }
            }
            "unit.move" -> {
                if (unit == null || unit.isDestroyed) return TurnIntentExecution(working, false, "The unit is no longer there")
                val destination = working.tileMap.getOrNull(intent.x, intent.y)
                if (destination == null || !unit.hasMovement() || !unit.movement.canMoveTo(destination) || !unit.movement.canReach(destination))
                    return TurnIntentExecution(working, false, "The unit cannot move there")
                unit.movement.headTowards(destination)
                if (unit.currentTile != destination)
                    unit.action = "moveTo ${intent.x},${intent.y}"
                else unit.action = null
            }
            "unit.groupMove" -> {
                if (intent.unitIds.isEmpty() || intent.unitIds.distinct().size != intent.unitIds.size)
                    return rejected("The unit cannot move there")
                val destination = working.tileMap.getOrNull(intent.x, intent.y)
                    ?: return rejected("The unit cannot move there")
                val movingUnits = ArrayList<MapUnit>()
                for (id in intent.unitIds) {
                    val moving = civ.units.getUnitById(id)
                    if (moving == null || moving.isDestroyed || !moving.hasMovement() ||
                        !moving.movement.canMoveTo(destination) || !moving.movement.canReach(destination))
                        return rejected("The unit cannot move there")
                    movingUnits.add(moving)
                }
                var movedAny = false
                for (moving in movingUnits) {
                    if (moving.isDestroyed || !moving.hasMovement()) continue
                    val tileToMove = try {
                        moving.movement.getTileToMoveToThisTurn(destination)
                    } catch (_: UnitMovement.UnreachableDestinationException) {
                        continue
                    }
                    if (tileToMove != moving.currentTile &&
                        (!moving.movement.canMoveTo(tileToMove) || !moving.movement.canReach(tileToMove)))
                        continue
                    moving.movement.moveToTile(tileToMove)
                    if (moving.currentTile != destination)
                        moving.action = "moveTo ${intent.x},${intent.y}"
                    else moving.action = null
                    movedAny = true
                }
                if (!movedAny) return rejected("The unit cannot move there")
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
                val saveCity = if (intent.flag) unit.currentTile.getCity() else null
                if (intent.flag && (saveCity == null || saveCity.civ != civ || saveCity.isPuppet))
                    return rejected("This promotion is no longer available")
                val ownedPromotions = unit.promotions.promotions.toMutableSet()
                var paidPromotions = 0
                val stateForConditionals = unit.cache.state
                for (name in intent.names) {
                    val promotion = working.ruleset.unitPromotions[name] ?: return rejected("This promotion is no longer available")
                    if (name in ownedPromotions || unit.type.name !in promotion.unitTypes ||
                        promotion.prerequisites.isNotEmpty() && promotion.prerequisites.none { it in ownedPromotions } ||
                        promotion.hasUnique(UniqueType.Unavailable, stateForConditionals) ||
                        promotion.getMatchingUniques(UniqueType.OnlyAvailable, GameContext.IgnoreConditionals)
                            .any { !it.conditionalsApply(stateForConditionals) })
                        return rejected("This promotion is no longer available")
                    if (!promotion.hasUnique(UniqueType.FreePromotion)) paidPromotions++
                    ownedPromotions.add(name)
                }
                if (unit.promotions.XP < unit.promotions.xpForNextNPromotions(paidPromotions))
                    return rejected("This promotion is no longer available")
                for (name in intent.names) unit.promotions.addPromotion(name)
                if (saveCity != null) {
                    saveCity.unitShouldUseSavedPromotion[unit.baseUnit.name] = true
                    saveCity.unitToPromotions[unit.baseUnit.name] = unit.promotions
                }
            }
            "diplomacy.declareWar" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This civilization is no longer available")
                val manager = civ.getDiplomacyManager(otherCiv) ?: return rejected("This civilization is no longer available")
                if (!manager.canDeclareWar() ||
                    working.ruleset.modOptions.hasUnique(UniqueType.DiplomaticRelationshipsCannotChange))
                    return rejected("This diplomacy action is no longer available")
                manager.declareWar()
            }
            "diplomacy.denounce" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This civilization is no longer available")
                val manager = civ.getDiplomacyManager(otherCiv) ?: return rejected("This civilization is no longer available")
                if (civ.isAtWarWith(otherCiv) || manager.hasFlag(DiplomacyFlags.Denunciation) ||
                    manager.hasFlag(DiplomacyFlags.DeclarationOfFriendship))
                    return rejected("This diplomacy action is no longer available")
                manager.denounce()
            }
            "diplomacy.friendship" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This civilization is no longer available")
                val manager = civ.getDiplomacyManager(otherCiv) ?: return rejected("This civilization is no longer available")
                if (!otherCiv.isMajorCiv || civ.isAtWarWith(otherCiv) ||
                    manager.hasFlag(DiplomacyFlags.DeclarationOfFriendship) ||
                    otherCiv.popupAlerts.any { it.type == AlertType.DeclarationOfFriendship && it.value == civ.civID })
                    return rejected("This diplomacy action is no longer available")
                otherCiv.popupAlerts.add(PopupAlert(AlertType.DeclarationOfFriendship, civ.civID))
            }
            "diplomacy.demand" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This civilization is no longer available")
                val demand = Demand.entries.firstOrNull { it.name == intent.names.firstOrNull() }
                    ?: return rejected("This diplomacy action is no longer available")
                val manager = civ.getDiplomacyManager(otherCiv) ?: return rejected("This civilization is no longer available")
                if (!demand.show(civ) || manager.hasFlag(demand.agreedToDemand) ||
                    otherCiv.popupAlerts.any { it.type == demand.demandAlert && it.value == civ.civID })
                    return rejected("This diplomacy action is no longer available")
                otherCiv.popupAlerts.add(PopupAlert(demand.demandAlert, civ.civID))
            }
            "diplomacy.protection" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This city-state is no longer available")
                if (!otherCiv.isCityState) return rejected("This city-state is no longer available")
                if (intent.flag) {
                    if (!otherCiv.cityStateFunctions.otherCivCanPledgeProtection(civ))
                        return rejected("This diplomacy action is no longer available")
                    otherCiv.cityStateFunctions.addProtectorCiv(civ)
                } else {
                    if (!otherCiv.cityStateFunctions.otherCivCanWithdrawProtection(civ))
                        return rejected("This diplomacy action is no longer available")
                    otherCiv.cityStateFunctions.removeProtectorCiv(civ)
                }
            }
            "diplomacy.giftGold" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This city-state is no longer available")
                if (!otherCiv.isCityState || civ.isAtWarWith(otherCiv) || intent.index !in listOf(250, 500, 1000) ||
                    civ.gold < intent.index)
                    return rejected("This diplomacy action is no longer available")
                otherCiv.cityStateFunctions.receiveGoldGift(civ, intent.index)
            }
            "diplomacy.giftImprovement" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This city-state is no longer available")
                val tile = working.tileMap.getOrNull(intent.x, intent.y)
                    ?: return rejected("This diplomacy action is no longer available")
                val resource = tile.tileResource
                val improvement = working.ruleset.tileImprovements[intent.names.firstOrNull()]
                    ?: return rejected("This diplomacy action is no longer available")
                if (!otherCiv.isCityState || civ.gold < 200 || tile.getCity()?.civ !== otherCiv ||
                    resource == null || resource.resourceType == ResourceType.Bonus || !otherCiv.canSeeResource(resource) ||
                    (tile.improvement != null && resource.isImprovedBy(tile.improvement!!)) ||
                    !resource.isImprovedBy(improvement.name) ||
                    !tile.improvementFunctions.canBuildImprovement(improvement, otherCiv.state) ||
                    otherCiv.getDiplomacyManager(civ)?.getInfluence()?.let { it < 60f } != false)
                    return rejected("This diplomacy action is no longer available")
                civ.addGold(-200)
                tile.stopWorkingOnImprovement()
                tile.setImprovement(improvement, otherCiv)
                otherCiv.cache.updateCivResources()
            }
            "diplomacy.tributeGold" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This city-state is no longer available")
                if (!otherCiv.isCityState || civ.isAtWarWith(otherCiv) ||
                    otherCiv.cityStateFunctions.getTributeWillingness(civ) < 0)
                    return rejected("This diplomacy action is no longer available")
                otherCiv.cityStateFunctions.tributeGold(civ)
            }
            "diplomacy.tributeWorker" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This city-state is no longer available")
                if (!otherCiv.isCityState || civ.isAtWarWith(otherCiv) ||
                    otherCiv.cityStateFunctions.getTributeWillingness(civ, demandingWorker = true) < 0)
                    return rejected("This diplomacy action is no longer available")
                otherCiv.cityStateFunctions.tributeWorker(civ)
            }
            "diplomacy.marriage" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This city-state is no longer available")
                if (!otherCiv.isCityState || !otherCiv.cityStateFunctions.canBeMarriedBy(civ))
                    return rejected("This diplomacy action is no longer available")
                val cityIds = otherCiv.cities.map { it.id }
                otherCiv.cityStateFunctions.diplomaticMarriage(civ)
                for (cityId in cityIds) civ.popupAlerts.add(PopupAlert(AlertType.DiplomaticMarriage, cityId))
            }
            "diplomacy.peace" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This city-state is no longer available")
                val manager = civ.getDiplomacyManager(otherCiv) ?: return rejected("This city-state is no longer available")
                val ally = otherCiv.allyCiv
                if (!otherCiv.isCityState || !civ.isAtWarWith(otherCiv) ||
                    manager.hasFlag(DiplomacyFlags.DeclaredWar) || ally != null && civ.isAtWarWith(ally))
                    return rejected("This diplomacy action is no longer available")
                TradeLogic(civ, otherCiv).apply {
                    val peaceOffer = TradeOffer(Constants.peaceTreaty, TradeOfferType.Treaty, speed = working.speed)
                    currentTrade.ourOffers.add(peaceOffer)
                    currentTrade.theirOffers.add(peaceOffer)
                    acceptTrade()
                }
            }
            "trade.propose" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This civilization is no longer available")
                val trade = intent.trade ?: return rejected("This trade is no longer valid")
                if (trade.ourOffers.isEmpty() && trade.theirOffers.isEmpty()) return rejected("This trade is no longer valid")
                if (otherCiv.tradeRequests.any { it.requestingCiv == civ.civID }) return rejected("This trade is no longer valid")
                if (!TradeEvaluation().isTradeValid(trade, otherCiv, civ)) return rejected("This trade is no longer valid")
                otherCiv.tradeRequests.add(TradeRequest(civ.civID, trade.clone()))
                civ.cache.updateCivResources()
            }
            "trade.retract" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This trade is no longer valid")
                val removed = otherCiv.tradeRequests.removeAll { it.requestingCiv == civ.civID }
                if (!removed) return rejected("This trade is no longer valid")
                civ.cache.updateCivResources()
            }
            "trade.accept", "trade.decline", "trade.dismiss" -> {
                val otherCiv = working.getCivilizationOrNull(intent.name)?.takeIf { it !== civ }
                    ?: return rejected("This trade is no longer valid")
                val trade = intent.trade
                val request = civ.tradeRequests.firstOrNull {
                    it.requestingCiv == otherCiv.civID && (trade == null || it.trade.equalTrade(trade))
                } ?: return rejected("This trade is no longer valid")
                if (intent.type == "trade.accept") {
                    if (!TradeEvaluation().isTradeValid(request.trade, civ, otherCiv))
                        return rejected("This trade is no longer valid")
                    civ.tradeRequests.remove(request)
                    TradeLogic(civ, otherCiv).apply {
                        currentTrade.set(request.trade)
                        acceptTrade()
                    }
                    otherCiv.addNotification("[${civ.civName}] has accepted your trade request",
                        NotificationCategory.Trade, NotificationIcon.Trade, civ.civName)
                } else {
                    civ.tradeRequests.remove(request)
                    if (intent.type == "trade.decline") {
                        request.decline(civ)
                        otherCiv.addNotification("[${civ.civName}] has denied your trade request",
                            NotificationCategory.Trade, NotificationIcon.Trade, civ.civName)
                    }
                }
            }
            "spy.move" -> {
                val spy = civ.espionageManager.spyList.firstOrNull { it.name == intent.name }
                if (spy == null || !spy.isAlive()) return rejected("The spy is no longer there")
                if (intent.cityId.isEmpty()) {
                    spy.moveTo(null)
                } else {
                    val targetCity = working.getCities().firstOrNull { it.id == intent.cityId }
                        ?: return rejected("This spy cannot move there")
                    if (!spy.canMoveTo(targetCity)) return rejected("This spy cannot move there")
                    spy.moveTo(targetCity)
                }
            }
            "spy.action" -> {
                val spy = civ.espionageManager.spyList.firstOrNull { it.name == intent.name }
                if (spy == null || !spy.isAlive()) return rejected("The spy is no longer there")
                when (intent.names.firstOrNull()) {
                    SpyAction.Coup.name -> {
                        if (!spy.canDoCoup()) return rejected("This spy action is no longer available")
                        spy.setAction(SpyAction.Coup, 1)
                    }
                    SpyAction.CounterIntelligence.name -> {
                        if (spy.getCityOrNull() == null) return rejected("This spy action is no longer available")
                        spy.setAction(SpyAction.CounterIntelligence, 10)
                    }
                    else -> return rejected("This spy action is no longer available")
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
                val tile = if (intent.flag) working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This construction cannot be purchased")
                    else null
                val improvement = (construction as? Building)?.getImprovementToCreate(working.ruleset, civ)
                if (improvement != null && tile != null && !city.cityConstructions.canPlaceCreateOneImprovementOn(improvement, tile))
                    return rejected("This construction cannot be purchased")
                if (improvement == null && tile != null) return rejected("This construction cannot be purchased")
                if (!city.cityConstructions.purchaseConstruction(construction, intent.index, false, stat, tile))
                    return rejected("This construction cannot be purchased")
            }
            "city.purchaseVariable" -> {
                val variableName = intent.names.firstOrNull()
                val construction = (working.ruleset.units[intent.name] ?: working.ruleset.buildings[intent.name]) as? INonPerpetualConstruction
                if (city == null || variableName == null || construction == null)
                    return rejected("This construction cannot be purchased")
                val cost = construction.getVariableBuyCost(city, variableName) ?: return rejected("This construction cannot be purchased")
                if (!city.cityConstructions.isConstructionPurchaseAllowed(construction, variableName, cost))
                    return rejected("This construction cannot be purchased")
                if (intent.index != -1 && city.cityConstructions.constructionQueue.getOrNull(intent.index) != intent.name)
                    return rejected("This construction cannot be purchased")
                val tile = if (intent.flag) working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This construction cannot be purchased")
                    else null
                val improvement = (construction as? Building)?.getImprovementToCreate(working.ruleset, civ)
                if (improvement != null && tile != null && !city.cityConstructions.canPlaceCreateOneImprovementOn(improvement, tile))
                    return rejected("This construction cannot be purchased")
                if (improvement == null && tile != null) return rejected("This construction cannot be purchased")
                if (!city.cityConstructions.purchaseConstruction(construction, intent.index, false, variableName, tile))
                    return rejected("This construction cannot be purchased")
            }
            "city.rename" -> {
                if (city == null || intent.name.isEmpty() || intent.name.length > 100) return rejected("This action is no longer available")
                city.name = intent.name
            }
            "city.annex" -> {
                if (city == null || !city.isPuppet || civ.hasUnique(UniqueType.MayNotAnnexCities))
                    return rejected("This action is no longer available")
                city.annexCity()
            }
            "city.raze" -> {
                if (city == null) return rejected("This action is no longer available")
                if (intent.flag) {
                    if (city.isPuppet || !city.canBeDestroyed()) return rejected("This action is no longer available")
                } else if (!city.isBeingRazed) return rejected("This action is no longer available")
                city.isBeingRazed = intent.flag
            }
            "city.sellBuilding" -> {
                val building = working.ruleset.buildings[intent.name] ?: return rejected("This building cannot be sold")
                if (city == null || !city.cityConstructions.isBuilt(building.name) || !building.isSellable() ||
                    city.isPuppet || civ.civConstructions.hasFreeBuilding(city, building) ||
                    city.hasSoldBuildingThisTurn && !working.gameParameters.godMode)
                    return rejected("This building cannot be sold")
                city.sellBuilding(building)
            }
            "city.savedPromotion" -> {
                if (city == null || working.ruleset.units[intent.name] == null) return rejected("This action is no longer available")
                city.unitShouldUseSavedPromotion[intent.name] = intent.flag
            }
            "city.buyTile" -> {
                val tile = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This tile cannot be purchased")
                if (city == null || !purchaseTile(city, tile)) return rejected("This tile cannot be purchased")
                city.reassignPopulation()
            }
            "city.buyTiles" -> {
                if (city == null || intent.names.isEmpty()) return rejected("This tile cannot be purchased")
                val tiles = ArrayList<Tile>()
                for (encoded in intent.names) {
                    val parts = encoded.split(",")
                    if (parts.size != 2) return rejected("This tile cannot be purchased")
                    val x = parts[0].toIntOrNull() ?: return rejected("This tile cannot be purchased")
                    val y = parts[1].toIntOrNull() ?: return rejected("This tile cannot be purchased")
                    tiles.add(working.tileMap.getOrNull(x, y) ?: return rejected("This tile cannot be purchased"))
                }
                var totalCost = 0
                for ((index, tile) in tiles.withIndex()) {
                    if (!city.expansion.canBuyTile(tile)) return rejected("This tile cannot be purchased")
                    totalCost += city.expansion.getGoldCostOfTile(tile, extraTiles = index)
                }
                if (!working.gameParameters.godMode && civ.gold < totalCost)
                    return rejected("This tile cannot be purchased")
                for (tile in tiles) city.expansion.buyTile(tile)
                city.reassignPopulation()
            }
            "city.claimTile" -> {
                val tile = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This tile cannot be claimed")
                if (city == null || !canClaimTile(city, tile)) return rejected("This tile cannot be claimed")
                city.expansion.takeOwnership(tile)
            }
            "city.toggleAutoLock" -> {
                if (city == null) return rejected("This action is no longer available")
                city.autoLockTiles = intent.flag
            }
            "city.workTile" -> {
                val tile = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This tile cannot be worked")
                if (city == null || city.isPuppet || tile !in city.getWorkableTiles()) return rejected("This tile cannot be worked")
                if (!city.workTile(tile)) return rejected("This tile cannot be worked")
                if (intent.flag && city.isWorked(tile)) city.lockTile(tile)
            }
            "city.stopWorkingTile" -> {
                val tile = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This tile cannot be worked")
                if (city == null || city.isPuppet || !city.stopWorkingTile(tile)) return rejected("This tile cannot be worked")
            }
            "city.lockTile" -> {
                val tile = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This tile cannot be locked")
                if (city == null || !city.isWorked(tile) || !city.lockTile(tile)) return rejected("This tile cannot be locked")
            }
            "city.unlockTile" -> {
                val tile = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This tile cannot be unlocked")
                if (city == null || !city.unlockTile(tile)) return rejected("This tile cannot be unlocked")
            }
            "city.reassignPopulation" -> {
                if (city == null) return rejected("This action is no longer available")
                city.reassignPopulation(intent.flag)
            }
            "city.avoidGrowth" -> {
                if (city == null) return rejected("This action is no longer available")
                city.avoidGrowth = intent.flag
                city.reassignPopulation()
            }
            "city.focus" -> {
                val focus = CityFocus.entries.firstOrNull { it.name == intent.name } ?: return rejected("This action is no longer available")
                if (city == null) return rejected("This action is no longer available")
                city.setCityFocus(focus)
                city.reassignPopulation()
            }
            "city.manualSpecialists" -> {
                if (city == null) return rejected("This action is no longer available")
                city.manualSpecialists = intent.flag
                if (!intent.flag) city.reassignPopulation() else city.cityStats.update()
            }
            "city.specialist" -> {
                if (city == null || city.isPuppet || intent.name !in working.ruleset.specialists) return rejected("This specialist is no longer available")
                val assigned = city.population.getNewSpecialists()[intent.name]
                if (intent.index == 1) {
                    val maxSpecialists = city.population.getMaxSpecialists()[intent.name]
                    if (assigned >= maxSpecialists || city.population.getFreePopulation() <= 0)
                        return rejected("This specialist is no longer available")
                } else if (intent.index == -1) {
                    if (assigned <= 0) return rejected("This specialist is no longer available")
                } else return rejected("This specialist is no longer available")
                city.population.specialistAllocations.add(intent.name, intent.index)
                city.manualSpecialists = true
                city.cityStats.update()
            }
            "city.queue" -> {
                val construction = resolveConstruction(intent.name)
                if (city == null || construction == null ||
                    construction is Building && construction.hasCreateOneImprovementUnique() ||
                    !construction.isBuildable(city.cityConstructions) || !city.cityConstructions.canAddToQueue(construction))
                    return rejected("This construction is no longer available")
                city.cityConstructions.addToQueue(construction, addToTop = intent.flag)
            }
            "city.queueTile" -> {
                val building = working.ruleset.buildings[intent.name] as? Building ?: return rejected("This construction is no longer available")
                val tile = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This construction is no longer available")
                val improvement = building.getImprovementToCreate(working.ruleset, civ) ?: return rejected("This construction is no longer available")
                if (city == null || !city.cityConstructions.canAddToQueue(building) ||
                    !city.cityConstructions.canPlaceCreateOneImprovementOn(improvement, tile))
                    return rejected("This construction is no longer available")
                city.cityConstructions.addToQueue(building, tile = tile)
            }
            "city.queueRemove" -> {
                if (city == null || intent.index !in city.cityConstructions.constructionQueue.indices)
                    return rejected("This construction is no longer available")
                city.cityConstructions.removeFromQueue(intent.index, false)
            }
            "city.queueRaise" -> {
                if (city == null || intent.index !in city.cityConstructions.constructionQueue.indices)
                    return rejected("This construction is no longer available")
                city.cityConstructions.raisePriority(intent.index)
            }
            "city.queueLower" -> {
                if (city == null || intent.index !in city.cityConstructions.constructionQueue.indices)
                    return rejected("This construction is no longer available")
                city.cityConstructions.lowerPriority(intent.index)
            }
            "city.queueTop" -> {
                if (city == null || intent.index !in city.cityConstructions.constructionQueue.indices ||
                    PerpetualConstruction.isNamePerpetual(city.cityConstructions.constructionQueue[intent.index], working.ruleset))
                    return rejected("This construction is no longer available")
                city.cityConstructions.moveEntryToTop(intent.index)
            }
            "city.queueEnd" -> {
                if (city == null || intent.index !in city.cityConstructions.constructionQueue.indices ||
                    PerpetualConstruction.isNamePerpetual(city.cityConstructions.constructionQueue[intent.index], working.ruleset))
                    return rejected("This construction is no longer available")
                city.cityConstructions.moveEntryToEnd(intent.index)
            }
            "city.removeQueueAll" -> {
                if (city == null || resolveConstruction(intent.name) == null ||
                    intent.name !in city.cityConstructions.constructionQueue)
                    return rejected("This construction is no longer available")
                city.cityConstructions.removeAllByName(intent.name)
            }
            "city.disableConstruction" -> {
                if (city == null || resolveConstruction(intent.name) == null) return rejected("This construction is no longer available")
                city.disabledConstructions.add(intent.name)
            }
            "city.enableConstruction" -> {
                if (city == null || resolveConstruction(intent.name) == null) return rejected("This construction is no longer available")
                city.disabledConstructions.remove(intent.name)
            }
            "civ.disableConstruction" -> {
                if (resolveConstruction(intent.name) == null) return rejected("This construction is no longer available")
                for (c in civ.cities) c.disabledConstructions.add(intent.name)
                civ.disabledCityConstructions.add(intent.name)
            }
            "civ.enableConstruction" -> {
                if (resolveConstruction(intent.name) == null) return rejected("This construction is no longer available")
                for (c in civ.cities) c.disabledConstructions.remove(intent.name)
                civ.disabledCityConstructions.remove(intent.name)
            }
            "civ.chooseGreatPerson" -> {
                val options = civ.greatPeople.getFreeGreatPersonOptions()
                if (options.none { it.name == intent.name } || civ.greatPeople.chooseFreeGreatPerson(intent.name) == null)
                    return rejected("This great person is no longer available")
            }
            "civ.goldToScience" -> {
                if (intent.index !in 0..100) return rejected("This setting is no longer available")
                civ.tech.goldPercentConvertedToScience = intent.index / 100f
                for (targetCity in civ.cities) targetCity.cityStats.update()
            }
            "civ.addConstructionAll", "civ.addConstructionTopAll", "civ.removeConstructionAll" -> {
                val construction = resolveConstruction(intent.name)
                if (construction == null || construction is Building && construction.type != BuildingType.Building ||
                    construction is Building && intent.type == "civ.addConstructionAll" && construction.hasCreateOneImprovementUnique() ||
                    civ.cities.size <= 1)
                    return rejected("This construction is no longer available")
                val candidates = civ.cities.filterNot { it.isPuppet || it.isInResistance() || it.isBeingRazed }
                if (candidates.isEmpty()) return rejected("This construction is no longer available")
                var changed = false
                for (targetCity in candidates) {
                    val constructions = targetCity.cityConstructions
                    when (intent.type) {
                        "civ.addConstructionAll" -> {
                            if (construction is PerpetualConstruction && construction.name in constructions.constructionQueue) continue
                            if (!constructions.canAddToQueue(construction)) continue
                            constructions.addToQueue(construction)
                            changed = true
                        }
                        "civ.addConstructionTopAll" -> {
                            val index = constructions.constructionQueue.indexOf(construction.name)
                            if (index > 0) {
                                constructions.moveEntryToTop(index)
                                changed = true
                            } else if (!(construction is Building && construction.hasCreateOneImprovementUnique()) &&
                                constructions.canAddToQueue(construction)) {
                                constructions.addToQueue(construction, addToTop = true)
                                changed = true
                            }
                        }
                        "civ.removeConstructionAll" -> {
                            if (construction.name !in constructions.constructionQueue) continue
                            constructions.removeAllByName(construction.name)
                            changed = true
                        }
                    }
                }
                if (!changed) return rejected("This construction is no longer available")
            }
            "unit.action" -> {
                if (unit == null) return rejected("The unit is no longer there")
                val type = UnitActionType.entries.firstOrNull { it.name == intent.name }
                if (type == null || type !in supportedUnitActions) return rejected("This action is not supported in simultaneous turns")
                if (type == UnitActionType.TriggerUnique && intent.names.isEmpty())
                    return rejected("This action is no longer available")
                val action = UnitActions.getUnitActions(unit, type).firstOrNull {
                    it.action != null && (intent.names.isEmpty() || it.id == intent.names.first())
                }?.action ?: return rejected("This action is no longer available")
                action.invoke()
            }
            "unit.nuke" -> {
                val target = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This action is no longer available")
                if (unit == null || unit.isDestroyed || !unit.canAttack() ||
                    !Nuke.mayUseNuke(MapUnitCombatant(unit), target))
                    return rejected("This action is no longer available")
                Nuke.NUKE(MapUnitCombatant(unit), target)
            }
            "unit.airSweep" -> {
                val target = working.tileMap.getOrNull(intent.x, intent.y) ?: return rejected("This action is no longer available")
                if (unit == null || unit.isDestroyed || !unit.canAttack() ||
                    target !in unit.getTile().getTilesInDistanceRange(IntRange(1, unit.getRange())))
                    return rejected("This action is no longer available")
                AirInterception.airSweep(MapUnitCombatant(unit), target)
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
            "religion.pantheon" -> {
                val manager = civ.religionManager
                if ((manager.religionState != ReligionState.None && manager.religionState != ReligionState.Pantheon) ||
                    !manager.canFoundOrExpandPantheon())
                    return rejected("This belief is no longer available")
                val expected = Counter<BeliefType>().apply { add(BeliefType.Pantheon, 1) }
                val beliefs = resolveBeliefs(working, civ, intent.names, expected)
                    ?: return rejected("This belief is no longer available")
                manager.chooseBeliefs(beliefs, manager.usingFreeBeliefs())
            }
            "religion.found" -> {
                val manager = civ.religionManager
                if (manager.religionState != ReligionState.FoundingReligion) return rejected("This religion is no longer available")
                val displayName = intent.value
                val iconName = intent.name
                if (displayName.isEmpty() || displayName.length > 100 || displayName == Constants.noReligionName ||
                    iconName !in working.ruleset.religions || iconName in working.religions ||
                    working.religions.values.any { it.displayName == displayName } ||
                    working.ruleset.religions.any { it == displayName })
                    return rejected("This religion is no longer available")
                val beliefs = resolveBeliefs(working, civ, intent.names, manager.getBeliefsToChooseAtFounding())
                    ?: return rejected("This belief is no longer available")
                manager.foundReligion(displayName, iconName)
                manager.chooseBeliefs(beliefs, manager.usingFreeBeliefs())
            }
            "religion.enhance" -> {
                val manager = civ.religionManager
                if (manager.religionState != ReligionState.EnhancingReligion) return rejected("This belief is no longer available")
                val beliefs = resolveBeliefs(working, civ, intent.names, manager.getBeliefsToChooseAtEnhancing())
                    ?: return rejected("This belief is no longer available")
                manager.chooseBeliefs(beliefs, manager.usingFreeBeliefs())
            }
            "religion.freeBeliefs" -> {
                val manager = civ.religionManager
                if (!manager.hasFreeBeliefs() ||
                    manager.religionState == ReligionState.FoundingReligion ||
                    manager.religionState == ReligionState.EnhancingReligion)
                    return rejected("This belief is no longer available")
                val beliefs = resolveBeliefs(working, civ, intent.names, manager.freeBeliefsAsEnums())
                    ?: return rejected("This belief is no longer available")
                manager.chooseBeliefs(beliefs, manager.usingFreeBeliefs())
            }
            "civ.diplomaticVote" -> {
                if (!civ.mayVoteForDiplomaticVictory()) return rejected("This vote is no longer available")
                var chosenCivId: String? = null
                if (intent.name.isNotEmpty()) {
                    val target = civ.diplomacyFunctions.getKnownCivsSorted(false).firstOrNull { it.civID == intent.name }
                        ?: return rejected("This vote is no longer available")
                    if (!target.isMajorCiv || target === civ) return rejected("This vote is no longer available")
                    chosenCivId = target.civID
                }
                civ.diplomaticVoteForCiv(chosenCivId)
            }
            "civ.dismissDiplomaticVotingResults" -> {
                if (!civ.shouldShowDiplomaticVotingResults()) return rejected("This action is no longer available")
                civ.addFlag(CivFlags.ShowDiplomaticVotingResults.name, -1)
            }
            "alert.resolve" -> {
                val alertType = AlertType.entries.firstOrNull { it.name == intent.name }
                    ?: return rejected("This notification is no longer available")
                val alert = civ.popupAlerts.firstOrNull { it.type == alertType && it.value == intent.value }
                    ?: return rejected("This notification is no longer available")
                val action = intent.names.firstOrNull() ?: "dismiss"
                fun removeAlert() { civ.popupAlerts.remove(alert) }
                fun findCiv(name: String): Civilization? =
                    working.getCivilizationOrNull(name) ?: working.civilizations.firstOrNull { it.civName == name }
                val demand = when (alertType) {
                    AlertType.DemandToStopSettlingCitiesNear -> Demand.DoNotSettleNearUs
                    AlertType.DemandToStopSpreadingReligion -> Demand.DoNotSpreadReligion
                    AlertType.DemandToStopSpyingOnUs -> Demand.DontSpyOnUs
                    AlertType.DemandToNotAttackUs -> Demand.DoNotAttackUs
                    else -> null
                }
                when {
                    alertType == AlertType.CityConquered -> {
                        val conqueredCity = working.getCities().firstOrNull { it.id == alert.value }
                        val stale = conqueredCity == null || conqueredCity.civ === civ
                        if (action == "dismiss" && stale) {
                            removeAlert()
                        } else {
                            if (conqueredCity == null || conqueredCity.civ === civ)
                                return rejected("This decision is no longer available")
                            val oneCity = civ.isOneCityChallenger()
                            when (action) {
                                "destroy" -> {
                                    if (!oneCity) return rejected("This decision is no longer available")
                                    conqueredCity.puppetCity(civ)
                                    conqueredCity.destroyCity()
                                }
                                "annex" -> {
                                    if (oneCity || civ.hasUnique(UniqueType.MayNotAnnexCities))
                                        return rejected("This decision is no longer available")
                                    conqueredCity.puppetCity(civ)
                                    conqueredCity.annexCity()
                                }
                                "puppet" -> {
                                    if (oneCity) return rejected("This decision is no longer available")
                                    conqueredCity.puppetCity(civ)
                                }
                                "raze" -> {
                                    if (oneCity || !conqueredCity.canBeDestroyed(justCaptured = true))
                                        return rejected("This decision is no longer available")
                                    conqueredCity.puppetCity(civ)
                                    if (!civ.hasUnique(UniqueType.MayNotAnnexCities)) conqueredCity.annexCity()
                                    conqueredCity.isBeingRazed = true
                                }
                                "liberate" -> {
                                    val foundingCiv = conqueredCity.foundingCivObject
                                    if (oneCity || foundingCiv == null || conqueredCity.civ === foundingCiv || foundingCiv === civ)
                                        return rejected("This decision is no longer available")
                                    conqueredCity.liberateCity(civ)
                                }
                                else -> return rejected("This decision is no longer available")
                            }
                            removeAlert()
                        }
                    }
                    alertType == AlertType.CityTraded -> {
                        val tradedCity = working.getCities().firstOrNull { it.id == alert.value }
                        when (action) {
                            "keep" -> removeAlert()
                            "liberate" -> {
                                val foundingCiv = tradedCity?.foundingCivObject
                                if (tradedCity == null || tradedCity.civ !== civ || foundingCiv == null ||
                                    foundingCiv === civ || civ.isAtWarWith(foundingCiv))
                                    return rejected("This decision is no longer available")
                                tradedCity.liberateCity(civ)
                                removeAlert()
                            }
                            "dismiss" -> {
                                if (tradedCity != null && tradedCity.civ === civ)
                                    return rejected("This decision is no longer available")
                                removeAlert()
                            }
                            else -> return rejected("This decision is no longer available")
                        }
                    }
                    alertType == AlertType.DiplomaticMarriage -> {
                        val marriageCity = working.getCities().firstOrNull { it.id == alert.value }
                        val stale = marriageCity == null || marriageCity.civ !== civ
                        if (action == "dismiss") {
                            if (!stale) return rejected("This decision is no longer available")
                            removeAlert()
                        } else {
                            if (stale || marriageCity == null) return rejected("This decision is no longer available")
                            val oneCity = civ.isOneCityChallenger()
                            when (action) {
                                "destroy" -> {
                                    if (!oneCity) return rejected("This decision is no longer available")
                                    marriageCity.destroyCity(overrideSafeties = true)
                                }
                                "annex" -> {
                                    if (oneCity || civ.hasUnique(UniqueType.MayNotAnnexCities))
                                        return rejected("This decision is no longer available")
                                    marriageCity.annexCity()
                                }
                                "puppet" -> {
                                    if (oneCity) return rejected("This decision is no longer available")
                                    marriageCity.isPuppet = true
                                    marriageCity.cityStats.update()
                                }
                                else -> return rejected("This decision is no longer available")
                            }
                            removeAlert()
                        }
                    }
                    alertType == AlertType.DeclarationOfFriendship -> {
                        val other = findCiv(alert.value)
                        val manager = other?.let { civ.getDiplomacyManager(it) }
                        val stale = other == null || other === civ || other.isDefeated() || manager == null ||
                            civ.isAtWarWith(other)
                        when (action) {
                            "dismiss" -> {
                                if (!stale) return rejected("This decision is no longer available")
                                removeAlert()
                            }
                            "accept", "decline" -> {
                                if (stale || other == null || manager == null)
                                    return rejected("This decision is no longer available")
                                if (action == "accept") manager.signDeclarationOfFriendship()
                                else manager.otherCivDiplomacy().setFlag(DiplomacyFlags.DeclinedDeclarationOfFriendship, 20)
                                removeAlert()
                            }
                            else -> return rejected("This decision is no longer available")
                        }
                    }
                    demand != null -> {
                        val other = findCiv(alert.value)
                        val manager = other?.let { civ.getDiplomacyManager(it) }
                        val stale = other == null || other === civ || other.isDefeated() || manager == null
                        when (action) {
                            "dismiss" -> {
                                if (!stale) return rejected("This decision is no longer available")
                                removeAlert()
                            }
                            "accept" -> {
                                if (stale || manager == null) return rejected("This decision is no longer available")
                                manager.agreeToDemand(demand)
                                removeAlert()
                            }
                            "refuse" -> {
                                if (stale || manager == null) return rejected("This decision is no longer available")
                                manager.refuseDemand(demand)
                                if (demand == Demand.DoNotAttackUs) manager.declareWar()
                                removeAlert()
                            }
                            else -> return rejected("This decision is no longer available")
                        }
                    }
                    alertType == AlertType.BulliedProtectedMinor ||
                        alertType == AlertType.AttackedProtectedMinor ||
                        alertType == AlertType.AttackedAllyMinor -> {
                        val involved = alert.value.split("@")
                        val bully = involved.getOrNull(0)?.let { findCiv(it) }
                        val cityState = involved.getOrNull(1)?.let { findCiv(it) }
                        val manager = bully?.let { civ.getDiplomacyManager(it) }
                        val cityStateManager = cityState?.let { it.getDiplomacyManager(civ) }
                        val stale = involved.size != 2 || bully == null || cityState == null || cityState === civ ||
                            bully.isDefeated() || manager == null || cityStateManager == null || !cityState.isCityState
                        when (action) {
                            "dismiss" -> {
                                if (!stale) return rejected("This decision is no longer available")
                                removeAlert()
                            }
                            "war" -> {
                                if (stale || bully == null || cityState == null || manager == null || cityStateManager == null)
                                    return rejected("This decision is no longer available")
                                if (civ.isAtWarWith(bully) ||
                                    working.ruleset.modOptions.hasUnique(UniqueType.DiplomaticRelationshipsCannotChange))
                                    return rejected("This decision is no longer available")
                                manager.sideWithCityState()
                                val warReason = if (alertType == AlertType.AttackedAllyMinor)
                                    WarType.AlliedCityStateWar else WarType.ProtectedCityStateWar
                                manager.declareWar(DeclareWarReason(warReason, cityState))
                                cityStateManager.influence += 20f
                                removeAlert()
                            }
                            "breakProtection" -> {
                                if (stale || cityState == null || manager == null)
                                    return rejected("This decision is no longer available")
                                if (!cityState.cityStateFunctions.getProtectorCivs().contains(civ))
                                    return rejected("This decision is no longer available")
                                manager.sideWithCityState()
                                civ.addNotification("You have broken your Pledge to Protect [${cityState.civName}]!",
                                    cityState.cityStateFunctions.getNotificationActions(),
                                    NotificationCategory.Diplomacy, cityState.civName)
                                cityState.cityStateFunctions.removeProtectorCiv(civ, forced = true)
                                removeAlert()
                            }
                            else -> return rejected("This decision is no longer available")
                        }
                    }
                    alertType == AlertType.RecapturedCivilian -> {
                        val position = try { HexCoord.fromString(alert.value) } catch (_: NumberFormatException) { null }
                        val tile = position?.let { working.tileMap.getOrNull(it.x, it.y) }
                        val capturedUnit = tile?.civilianUnit
                        val originalOwner = capturedUnit?.originalOwningCiv
                        val stale = tile == null || capturedUnit == null || originalOwner == null || originalOwner.isDefeated()
                        when (action) {
                            "dismiss" -> {
                                if (!stale) return rejected("This decision is no longer available")
                                removeAlert()
                            }
                            "return" -> {
                                if (stale || tile == null || capturedUnit == null || originalOwner == null)
                                    return rejected("This decision is no longer available")
                                val unitName = capturedUnit.baseUnit.name
                                val closestCity = originalOwner.cities.minByOrNull {
                                    it.getCenterTile().aerialDistanceTo(tile)
                                }
                                capturedUnit.destroy()
                                if (closestCity != null)
                                    originalOwner.units.placeUnitNearTile(closestCity.location.toHexCoord(), unitName)
                                if (originalOwner.isCityState) {
                                    originalOwner.getDiplomacyManagerOrMeet(civ).addInfluence(45f)
                                } else if (originalOwner.isMajorCiv) {
                                    originalOwner.getDiplomacyManagerOrMeet(civ)
                                        .setModifier(DiplomaticModifiers.ReturnedCapturedUnits, 20f)
                                }
                                val notificationSequence = sequence {
                                    yield(LocationAction(tile.position))
                                    if (closestCity != null) yield(LocationAction(closestCity.location))
                                    yield(DiplomacyAction(civ))
                                    yield(CivilopediaAction("Tutorial/Barbarians"))
                                }
                                originalOwner.addNotification(
                                    "Your captured [${unitName}] has been returned by [${civ.civName}]",
                                    notificationSequence, NotificationCategory.Diplomacy, NotificationIcon.Trade,
                                    unitName, civ.civName
                                )
                                removeAlert()
                            }
                            "keep" -> {
                                if (stale || capturedUnit == null) return rejected("This decision is no longer available")
                                BattleUnitCapture.captureOrConvertToWorker(capturedUnit, civ)
                                removeAlert()
                            }
                            else -> return rejected("This decision is no longer available")
                        }
                    }
                    alertType == AlertType.Event -> {
                        val parts = alert.value.split(Constants.stringSplitCharacter)
                        val eventName = parts.firstOrNull().orEmpty()
                        var alertUnit: MapUnit? = null
                        for (i in 1 until parts.size) {
                            if (!parts[i].startsWith("unitId=")) continue
                            val unitId = parts[i].substringAfter("unitId=").toIntOrNull() ?: continue
                            alertUnit = civ.units.getUnitById(unitId)
                        }
                        val event = working.ruleset.events[eventName]
                        val choices = event?.getMatchingChoices(GameContext(civInfo = civ, unit = alertUnit))?.toList()
                        val stale = choices == null || choices.isEmpty()
                        when (action) {
                            "dismiss" -> {
                                if (!stale) return rejected("This decision is no longer available")
                                removeAlert()
                            }
                            "choose" -> {
                                if (choices == null || choices.isEmpty())
                                    return rejected("This decision is no longer available")
                                val choice = choices.getOrNull(intent.index)
                                    ?: return rejected("This decision is no longer available")
                                choice.triggerChoice(civ, alertUnit)
                                removeAlert()
                            }
                            else -> return rejected("This decision is no longer available")
                        }
                    }
                    alertType == AlertType.Denounced -> {
                        when (action) {
                            "dismiss" -> removeAlert()
                            "war" -> {
                                val other = findCiv(alert.value)
                                if (other == null || other === civ || other.isDefeated())
                                    return rejected("This diplomacy action is no longer available")
                                val manager = civ.getDiplomacyManager(other)
                                    ?: return rejected("This diplomacy action is no longer available")
                                if (!manager.canDeclareWar() ||
                                    working.ruleset.modOptions.hasUnique(UniqueType.DiplomaticRelationshipsCannotChange))
                                    return rejected("This diplomacy action is no longer available")
                                manager.declareWar()
                                removeAlert()
                            }
                            else -> return rejected("This diplomacy action is no longer available")
                        }
                    }
                    alertType in setOf(
                        AlertType.Defeated, AlertType.WonderBuilt, AlertType.TechResearched,
                        AlertType.WarDeclaration, AlertType.FirstContact, AlertType.BorderConflict,
                        AlertType.TilesStolen, AlertType.CitySettledNearOtherCivDespiteOurPromise,
                        AlertType.ReligionSpreadDespiteOurPromise, AlertType.SpyingOnUsDespiteOurPromise,
                        AlertType.AttackedUsDespitePromise, AlertType.AcceptingDemand,
                        AlertType.RejectingDemand, AlertType.GoldenAge, AlertType.StartIntro,
                        AlertType.GameHasBeenWon, AlertType.LuaError
                    ) -> {
                        if (action != "dismiss") return rejected("This notification is no longer available")
                        removeAlert()
                    }
                    else -> return rejected("This notification is no longer available")
                }
            }
            "event.choose" -> {
                val event = working.ruleset.events[intent.name] ?: return rejected("This event is no longer available")
                if (event.presentation != Event.Presentation.Floating) return rejected("This event is no longer available")
                val eventUnit = if (intent.unitId == -1) null
                    else civ.units.getUnitById(intent.unitId) ?: return rejected("This event is no longer available")
                val choices = event.getMatchingChoices(GameContext(civInfo = civ, unit = eventUnit))?.toList()
                    ?: return rejected("This event is no longer available")
                val choice = choices.getOrNull(intent.index) ?: return rejected("This event is no longer available")
                choice.triggerChoice(civ, eventUnit)
            }
            "civ.dismissPolicyPicker" -> {
                civ.policies.shouldOpenPolicyPicker = false
            }
            "civ.dismissMoveSpies" -> {
                civ.espionageManager.dismissedShouldMoveSpies = true
            }
            "turn.ready" -> {
                working.playersFinishedThisTurn.add(civ.civID)
            }
            else -> return TurnIntentExecution(working, false, "This action is not supported in simultaneous turns")
        }
        return TurnIntentExecution(working, true)
    }

    private fun resolveBeliefs(
        working: GameInfo,
        civ: Civilization,
        names: List<String>,
        expected: Counter<BeliefType>
    ): List<Belief>? {
        if (names.size != expected.sumValues() || names.isEmpty() || names.distinct().size != names.size)
            return null
        val beliefs = ArrayList<Belief>()
        for (name in names) {
            val belief = working.ruleset.beliefs[name] ?: return null
            if (belief.type == BeliefType.None || belief.type == BeliefType.Any) return null
            if (civ.religionManager.getReligionWithBelief(belief) != null) return null
            if (belief.getMatchingUniques(UniqueType.OnlyAvailable, GameContext.IgnoreConditionals)
                    .any { !it.conditionalsApply(civ.state) }) return null
            if (belief.getMatchingUniques(UniqueType.Unavailable, civ.state).any()) return null
            beliefs.add(belief)
        }
        val remaining = Counter<BeliefType>()
        for ((type, count) in expected) if (count > 0) remaining[type] = count
        for (belief in beliefs) {
            if (remaining[belief.type] > 0) {
                remaining.add(belief.type, -1)
            } else if (remaining[BeliefType.Any] > 0) {
                remaining.add(BeliefType.Any, -1)
            } else {
                return null
            }
        }
        if (remaining.sumValues() != 0) return null
        return beliefs
    }

    fun copy(source: GameInfo): GameInfo {
        // GameInfo.clone() shares mutable values (including parameters and neutral roads).
        // Use the save boundary so rejected execution cannot leak state through shared references.
        val copy = json().fromJson(GameInfo::class.java, json().toJson(source))
        copy.isExecutingAuthoritativeTurn = true
        copy.setTransients(source.ruleset)
        return copy
    }

    /** Actions whose callbacks complete synchronously and need no local picker or confirmation. */
    val supportedUnitActions = setOf(
        UnitActionType.FoundCity,
        UnitActionType.Skip,
        UnitActionType.Automate,
        UnitActionType.Explore,
        UnitActionType.HurryResearch,
        UnitActionType.HurryPolicy,
        UnitActionType.HurryWonder,
        UnitActionType.HurryBuilding,
        UnitActionType.FoundReligion,
        UnitActionType.EnhanceReligion,
        UnitActionType.SpreadReligion,
        UnitActionType.RemoveHeresy,
        UnitActionType.ConductTradeMission,
        UnitActionType.AddInCapital,
        UnitActionType.GiftUnit,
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
        UnitActionType.Transform,
        UnitActionType.TriggerUnique
    )
}
