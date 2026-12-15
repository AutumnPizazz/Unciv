package com.unciv.view

import com.unciv.logic.multiplayer.TurnIntent
import com.unciv.UncivGame
import com.unciv.logic.automation.Automation
import com.unciv.logic.battle.Battle
import com.unciv.logic.battle.CityCombatant
import com.unciv.logic.city.City
import com.unciv.logic.city.CityFlags
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.city.StatTreeNode
import com.unciv.logic.city.CityFocus
import com.unciv.logic.city.CityResources
import com.unciv.logic.city.GreatPersonPointsBreakdown
import com.unciv.logic.map.tile.Tile
import com.unciv.models.ruleset.INonPerpetualConstruction
import com.unciv.models.Counter
import com.unciv.models.ruleset.Building
import com.unciv.models.ruleset.IConstruction
import com.unciv.models.ruleset.PerpetualConstruction
import com.unciv.models.ruleset.Ruleset
import com.unciv.models.ruleset.tile.ResourceSupplyList
import com.unciv.models.ruleset.tile.TileImprovement
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.models.stats.Stat
import com.unciv.models.stats.Stats
import com.unciv.logic.map.tile.RoadStatus
import yairm210.purity.annotations.Readonly

/** View of a [City] from the perspective of the viewer's [gameView]. UI should use this and not city directly.
 * This should only be for cities we can see as if we own them - our cities, spied cities, or if we're spectator */
class CityView(city: City,
               viewer: Civilization,
               spectatorMode: Boolean = false,
               gameView: GameView) : ForeignCityView(city, viewer, spectatorMode, gameView) {
    @Readonly internal fun getCity(): City = city

    // Navigation
    /** The viewing player's full CivView (always a self-view). For the city's owning civ, use [owningCiv]. */
    @Readonly fun viewingCiv(): CivView = gameView.civView

    /** Cities the viewer can page through in CityScreen: own cities normally, or spy-visited cities when spying. */
    @Readonly fun getViewableCities(): List<CityView> {
        val isSpying = city.civ !== viewer && viewer.gameInfo.isEspionageEnabled() && !viewer.isSpectator
        return if (isSpying) viewer.espionageManager.getCitiesWithOurSpies()
            .filter { it.civ != viewer }
            .map { gameView.getCityView(it) }
        else city.civ.cities.map { gameView.getCityView(it) }
    }

    // Data retrieval
    /** Cities of the same civ within [maxDistance] of this city */
    @Readonly fun getNeighboringOwnCities(maxDistance: Int = 12): List<CityView> =
        city.getNeighboringCities(maxDistance).filter { it.civ == city.civ }.map { gameView.getCityView(it) }
    @Readonly fun getRoadTypeOfConnectionToCapital(): RoadStatus = city.cityStats.getRoadTypeOfConnectionToCapital()
    @Readonly fun isInRange(tileView: TileView): Boolean = tileView.unwrap() in city.tilesInRange

    @Deprecated("Scheduled for removal")
    @Readonly fun tileView(tile: Tile): TileView = gameView.tileMapView.getTile(tile)

    @Readonly fun getWorkRange(): Int = city.getWorkRange()
    @Readonly fun isWorked(tileView: TileView): Boolean = city.isWorked(getTile(tileView))
    @Readonly fun canBuyTile(tileView: TileView): Boolean = city.expansion.canBuyTile(getTile(tileView))
    @Readonly fun getGoldCostOfTile(tileView: TileView, extraTiles: Int = 0): Int =
        city.expansion.getGoldCostOfTile(getTile(tileView), extraTiles)
    // Population
    @Readonly fun getFreePopulation(): Int = city.population.getFreePopulation()
    @Readonly fun getFoodStored(): Int = city.population.foodStored
    @Readonly fun getFoodToNextPopulation(): Int = city.population.getFoodToNextPopulation()
    @Readonly fun getMaxSpecialists(): Counter<String> = city.population.getMaxSpecialists()
    @Readonly fun getNewSpecialists(): Counter<String> = city.population.getNewSpecialists()
    val manualSpecialists: Boolean get() = city.manualSpecialists
    @Readonly fun getNumTurnsToStarvation(): Int? = city.population.getNumTurnsToStarvation()
    @Readonly fun getNumTurnsToNewPopulation(): Int? = city.population.getNumTurnsToNewPopulation()
    @Readonly fun foodForNextTurn(): Int = city.foodForNextTurn()
    @Readonly fun getStatsOfSpecialist(specialistName: String): Stats = city.cityStats.getStatsOfSpecialist(specialistName)

    // City state
    val demandedResource: String get() = city.demandedResource
    @Readonly fun getFlag(flag: CityFlags): Int = city.getFlag(flag)
    @Readonly fun getCityFocus(): CityFocus = city.getCityFocus()
    val avoidGrowth: Boolean get() = city.avoidGrowth
    @Readonly fun getState(): GameContext = city.state

    // Stats
    @Readonly fun getCurrentCityStats(): Stats = city.cityStats.currentCityStats
    @Readonly fun getHappinessList(): Map<String, Float> = city.cityStats.happinessList
    @Readonly fun getBaseStatTree(): StatTreeNode = city.cityStats.baseStatTree
    @Readonly fun getStatPercentBonusTree(): StatTreeNode = city.cityStats.statPercentBonusTree
    @Readonly fun getFinalStatList(): Map<String, Stats> = city.cityStats.finalStatList
    @Readonly fun getVariableValue(variableName: String): Int = city.getVariable(variableName)
    @Readonly fun getVariableYield(variableName: String): Int = city.cityStats.getSettledVariableYield(variableName)

    // Expansion
    @Readonly fun hasChoosableTiles(): Boolean = city.expansion.getChoosableTiles().any()
    @Readonly fun getCultureToNextTile(): Int = city.expansion.getCultureToNextTile()
    @Readonly fun getCultureStored(): Int = city.expansion.cultureStored

    // Constructions
    val constructions: CityConstructionsView get() = CityConstructionsView(city.cityConstructions, gameView, viewer, spectatorMode)
    @Readonly fun getBuiltBuildings(): Sequence<Building> = city.cityConstructions.getBuiltBuildings()
    @Readonly fun hasMatchingUnique(uniqueType: UniqueType): Boolean = city.getMatchingUniques(uniqueType).any()
    @Readonly fun getDisabledConstructions(): Set<String> = city.disabledConstructions
    @Readonly fun isStatRelated(stat: Stat, building: Building): Boolean = building.isStatRelated(stat, city)
    @Readonly fun getProductionTooltip(construction: PerpetualConstruction): String = construction.getProductionTooltip(city)
    @Readonly fun getResourceRequirementsPerTurn(construction: IConstruction): Counter<String> =
        if (construction is BaseUnit) construction.getResourceRequirementsPerTurn(city.civ.state)
        else construction.getResourceRequirementsPerTurn(city.state)
    @Readonly fun getStockpiledResourceRequirements(construction: IConstruction): Counter<String> =
        construction.getStockpiledResourceRequirements(city.state)
    @Readonly fun getConstructionProductionCost(construction: INonPerpetualConstruction): Int =
        construction.getProductionCost(city.civ, city)
    @Readonly fun getUnitDescription(unit: BaseUnit): String = unit.getDescription(city)
    @Readonly fun getBuildingDescription(building: Building): String = building.getDescription(city, true)
    @Readonly fun getConversionRate(construction: PerpetualConstruction): Int = construction.getConversionRate(city)
    @Readonly fun getGoldForSellingBuilding(buildingName: String): Int = city.getGoldForSellingBuilding(buildingName)
    @Readonly fun hasSoldBuildingThisTurn(): Boolean = city.hasSoldBuildingThisTurn
    @Readonly fun isGodModeEnabled(): Boolean = city.civ.gameInfo.gameParameters.godMode
    @Readonly fun getUnitShouldUseSavedPromotion(baseUnit: String): Boolean? = city.unitShouldUseSavedPromotion[baseUnit]
    @Readonly fun getGarrison(): MapUnitView? = city.getGarrison()?.let { gameView.getMapUnitView(it) }
    @Readonly fun canBeDestroyed(): Boolean = city.canBeDestroyed()
    @Readonly fun getExpandRange(): Int = city.getExpandRange()
    @Readonly fun chooseNewTileToOwn(): TileView? = city.expansion.chooseNewTileToOwn()?.let { gameView.tileMapView.getTile(it) }
    @Readonly fun getImprovementToCreate(construction: Building): TileImprovement? =
        construction.getImprovementToCreate(city.getRuleset(), city.civ)
    @Readonly fun hasFreeBuilding(building: Building): Boolean =
        city.civ.civConstructions.hasFreeBuilding(city, building)

    // Resources/misc
    @Readonly fun getResourceStockpiles(): Counter<String> = city.resourceStockpiles
    @Readonly fun getCityResourcesAvailableToCity(): ResourceSupplyList = CityResources.getCityResourcesAvailableToCity(city)
    @Readonly fun getGreatPersonPointsBreakdown(): GreatPersonPointsBreakdown = GreatPersonPointsBreakdown(city)
    @Readonly fun getRuleset(): Ruleset = city.getRuleset()
    @Readonly fun getBuildingStats(building: Building): Stats = building.getStats(city)

    @Readonly fun getStatReserve(stat: Stat): Int = city.getStatReserve(stat)
    @Readonly fun canBePurchasedWithAnyStat(construction: INonPerpetualConstruction): Boolean =
        construction.canBePurchasedWithAnyStat(city)
    @Readonly fun canBePurchasedWithStat(construction: INonPerpetualConstruction, stat: Stat): Boolean =
        construction.canBePurchasedWithStat(city, stat)

    @Readonly fun isOwnedTile(tileView: TileView): Boolean = tileView.unwrap().getCity() === city
    @Readonly fun getStatDiffForImprovement(tileView: TileView, improvement: TileImprovement): Stats =
        tileView.unwrap().stats.getStatDiffForImprovement(improvement, city.civ, city)
    @Readonly fun rankStatsValue(stats: Stats): Float = Automation.rankStatsValue(stats, gameView.getCivView(city.civ))
    /** CN claim-tile UI: allows resolving the model [Tile] behind a [TileView] for the [com.unciv.ui.screens.cityscreen.CityScreenTileTable] claim button */
    @Readonly fun getTile(tileView: TileView): Tile = tileView.unwrap()

    // ACTIONS
    private fun canChangeState(): Boolean {
        if (gameView.isAuthorityClient()) return false
        if (city.civ !== viewer) return false
        val worldScreen = UncivGame.Current.worldScreen
        if (viewer.gameInfo.isSimultaneousTurnsMode() && worldScreen?.gameInfo === viewer.gameInfo)
            return worldScreen.canChangeState
        return viewer.isCurrentPlayer()
    }

    private fun submitCityIntent(type: String, x: Int = 0, y: Int = 0, name: String = "",
                                 index: Int = -1, flag: Boolean = false,
                                 names: ArrayList<String> = ArrayList()): Boolean? =
        submitAuthorityIntent(TurnIntent(
            civId = city.civ.civID, cityId = city.id, type = type,
            x = x, y = y, name = name, index = index, flag = flag, names = names
        ))

    fun tryLockTile(tileView: TileView): Boolean {
        val position = tileView.position()
        val submitted = submitCityIntent("city.lockTile", x = position.x, y = position.y)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        if (!isWorked(tileView)) return false
        var result = false
        runSimultaneousCityChange { result = city.lockTile(getTile(tileView)) }
        return result
    }
    fun tryUnlockTile(tileView: TileView): Boolean {
        val position = tileView.position()
        val submitted = submitCityIntent("city.unlockTile", x = position.x, y = position.y)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        var result = false
        runSimultaneousCityChange { result = city.unlockTile(getTile(tileView)) }
        return result
    }
    fun tryBuyTile(tileView: TileView): Boolean {
        val position = tileView.position()
        val submitted = submitCityIntent("city.buyTile", x = position.x, y = position.y)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        if (!city.expansion.canBuyTile(getTile(tileView))) return false
        runSimultaneousCityChange { city.expansion.buyTile(getTile(tileView)) }
        return true
    }
    fun tryBuyTiles(tileViews: Collection<TileView>): Boolean {
        if (tileViews.isEmpty()) return false
        val names = ArrayList<String>(tileViews.size)
        for (tileView in tileViews) {
            val position = tileView.position()
            names.add("${position.x},${position.y}")
        }
        val submitted = submitCityIntent("city.buyTiles", names = names)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        try {
            for (tileView in tileViews) {
                if (!city.expansion.canBuyTile(getTile(tileView))) return false
                runSimultaneousCityChange { city.expansion.buyTile(getTile(tileView)) }
            }
        } catch (ex: Exception) {
            if (ex::class.simpleName != "NotEnoughGoldToBuyTileException") throw ex
            return false
        }
        return true
    }
    fun tryWorkTile(tileView: TileView, lockTile: Boolean = false): Boolean {
        val position = tileView.position()
        val submitted = submitCityIntent("city.workTile", x = position.x, y = position.y,
            flag = lockTile || city.autoLockTiles)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        var result = false
        runSimultaneousCityChange { result = city.workTile(getTile(tileView)) }
        return result
    }
    fun tryStopWorkingTile(tileView: TileView): Boolean {
        val position = tileView.position()
        val submitted = submitCityIntent("city.stopWorkingTile", x = position.x, y = position.y)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        var result = false
        runSimultaneousCityChange { result = city.stopWorkingTile(getTile(tileView)) }
        return result
    }
    /** Auto-lock a worked tile. This used to mutate [City.lockedTiles] directly, which bypassed
     *  simultaneous-turn recording: the change only survived because settlement reconciled it as a
     *  catch-all, and was lost outright when the player never submitted the turn. */
    fun tryAutoLockTile(tileView: TileView) {
        val position = tileView.position()
        val submitted = submitCityIntent("city.lockTile", x = position.x, y = position.y)
        if (submitted != null) return
        runSimultaneousCityChange { city.lockTile(getTile(tileView)) }
    }
    /** Toggle the city's auto-lock setting inside the simultaneous-turn recording wrapper. */
    fun toggleAutoLockTiles() {
        val submitted = submitCityIntent("city.toggleAutoLock", flag = !city.autoLockTiles)
        if (submitted != null) return
        runSimultaneousCityChange { city.autoLockTiles = !city.autoLockTiles }
    }
    /** Claim an unowned tile for this city inside the simultaneous-turn recording wrapper. */
    fun tryClaimTile(tile: Tile) {
        val submitted = submitCityIntent("city.claimTile", x = tile.position.x, y = tile.position.y)
        if (submitted != null) return
        runSimultaneousCityChange { city.expansion.takeOwnership(tile) }
    }
    private fun runSimultaneousCityChange(action: () -> Unit) {
        if (gameView.isAuthorityClient()) return
        UncivGame.Current.worldScreen?.runAndRecordSimultaneousGameStateChange(
            com.unciv.models.UnitActionType.ConstructImprovement, action
        ) ?: action()
    }

    fun tryAddToQueue(name: String): Boolean {
        val submitted = submitCityIntent("city.queue", name = name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.cityConstructions.addToQueue(name) }
        return true
    }
    fun tryRemoveFromQueue(index: Int, automatic: Boolean): Boolean {
        val submitted = submitCityIntent("city.queueRemove", index = index)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.cityConstructions.removeFromQueue(index, automatic) }
        return true
    }
    fun tryRaisePriority(index: Int): Int? {
        val submitted = submitCityIntent("city.queueRaise", index = index)
        if (submitted != null) return if (submitted) (index - 1).coerceAtLeast(0) else null
        if (!canChangeState()) return null
        var result: Int? = null
        runSimultaneousCityChange { result = city.cityConstructions.raisePriority(index) }
        return result
    }
    fun tryLowerPriority(index: Int): Int? {
        val submitted = submitCityIntent("city.queueLower", index = index)
        if (submitted != null) return if (submitted) (index + 1).coerceAtMost(city.cityConstructions.constructionQueue.lastIndex.coerceAtLeast(0)) else null
        if (!canChangeState()) return null
        var result: Int? = null
        runSimultaneousCityChange { result = city.cityConstructions.lowerPriority(index) }
        return result
    }
    // TODO Citystats being stateful breaks the "stateless" ideal of View API, think about this :/
    fun updateTileStats(): Boolean {
        city.cityStats.updateTileStats()
        return true
    }

    // TODO Citystats being stateful breaks the "stateless" ideal of View API, think about this :/
    fun updateCityStats(): Boolean {
        city.cityStats.update()
        return true
    }
    fun tryRenameCity(name: String): Boolean {
        val submitted = submitCityIntent("city.rename", name = name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.name = name }
        return true
    }
    fun tryAnnexCity(): Boolean {
        val submitted = submitCityIntent("city.annex")
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.annexCity() }
        return true
    }
    fun trySetRazing(raze: Boolean): Boolean {
        val submitted = submitCityIntent("city.raze", flag = raze)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.isBeingRazed = raze }
        return true
    }
    fun tryAddToQueueWithTile(construction: IConstruction, tileView: TileView): Boolean {
        val position = tileView.position()
        val submitted = submitCityIntent("city.queueTile", x = position.x, y = position.y, name = construction.name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange {
            city.cityConstructions.addToQueue(construction, tile = tileView.unwrap())
        }
        return true
    }
    fun trySetUnitShouldUseSavedPromotion(baseUnit: String, value: Boolean): Boolean {
        val submitted = submitCityIntent("city.savedPromotion", name = baseUnit, flag = value)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.unitShouldUseSavedPromotion[baseUnit] = value }
        return true
    }
    fun trySellBuilding(construction: Building): Boolean {
        val submitted = submitCityIntent("city.sellBuilding", name = construction.name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.sellBuilding(construction) }
        return true
    }
    fun tryMoveEntryToTop(index: Int): Boolean {
        val submitted = submitCityIntent("city.queueTop", index = index)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.cityConstructions.moveEntryToTop(index) }
        return true
    }
    fun tryMoveEntryToEnd(index: Int): Boolean {
        val submitted = submitCityIntent("city.queueEnd", index = index)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.cityConstructions.moveEntryToEnd(index) }
        return true
    }
    fun tryAddToQueueConstruction(construction: IConstruction, addToTop: Boolean = false): Boolean {
        val submitted = submitCityIntent("city.queue", name = construction.name, flag = addToTop)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.cityConstructions.addToQueue(construction, addToTop = addToTop) }
        return true
    }
    fun tryRemoveAllByName(name: String): Boolean {
        val submitted = submitCityIntent("city.removeQueueAll", name = name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.cityConstructions.removeAllByName(name) }
        return true
    }
    fun tryDisableConstruction(name: String): Boolean {
        val submitted = submitCityIntent("city.disableConstruction", name = name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.disabledConstructions.add(name) }
        return true
    }
    fun tryEnableConstruction(name: String): Boolean {
        val submitted = submitCityIntent("city.enableConstruction", name = name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.disabledConstructions.remove(name) }
        return true
    }
    fun tryReassignPopulation(resetLocked: Boolean = false): Boolean {
        val submitted = submitCityIntent("city.reassignPopulation", flag = resetLocked)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.reassignPopulation(resetLocked) }
        return true
    }
    fun tryToggleAvoidGrowth(): Boolean {
        val submitted = submitCityIntent("city.avoidGrowth", flag = !city.avoidGrowth)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange {
            city.avoidGrowth = !city.avoidGrowth
            city.reassignPopulation()
        }
        return true
    }
    fun tryEnableManualSpecialists(): Boolean {
        val submitted = submitCityIntent("city.manualSpecialists", flag = true)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange { city.manualSpecialists = true }
        return true
    }
    fun tryDisableManualSpecialists(): Boolean {
        val submitted = submitCityIntent("city.manualSpecialists", flag = false)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange {
            city.manualSpecialists = false
            city.reassignPopulation()
        }
        return true
    }
    fun tryAssignSpecialist(specialistName: String): Boolean {
        val submitted = submitCityIntent("city.specialist", name = specialistName, index = 1)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange {
            city.population.specialistAllocations.add(specialistName, 1)
            city.manualSpecialists = true
            city.cityStats.update()
        }
        return true
    }
    fun tryUnassignSpecialist(specialistName: String): Boolean {
        val submitted = submitCityIntent("city.specialist", name = specialistName, index = -1)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange {
            city.population.specialistAllocations.add(specialistName, -1)
            city.manualSpecialists = true
            city.cityStats.update()
        }
        return true
    }
    fun trySetCityFocus(focus: CityFocus): Boolean {
        val submitted = submitCityIntent("city.focus", name = focus.name)
        if (submitted != null) return submitted
        if (!canChangeState()) return false
        runSimultaneousCityChange {
            city.setCityFocus(focus)
            city.reassignPopulation()
        }
        return true
    }

    /** Meant to be called only after all prerequisite checks (e.g. [canBombard]/[getBombardableTiles]) have been done. */
    fun tryBombard(attackableTileView: AttackableTileView): Battle.DamageDealt {
        if (gameView.isAuthorityClient()) return Battle.DamageDealt.None
        lateinit var result: Battle.DamageDealt
        runSimultaneousCityChange {
            result = Battle.attackOrNuke(CityCombatant(city), attackableTileView.unwrap())
        }
        return result
    }

}

// Helpers built on top of the view API, rather than being part of it
@Readonly fun CityView.isStarving(): Boolean = foodForNextTurn() < 0
@Readonly fun CityView.isGrowing(): Boolean = foodForNextTurn() > 0
@Readonly fun CityView.currentConstructionName(): String = constructions.currentConstructionName()

/** Explored tiles in work range that belong to this city's civ and could be worked */
@Readonly fun CityView.getWorkableTiles(): Sequence<TileView> =
    getCenterTile().getExploredTilesInDistance(getWorkRange()).filter { it.getOwner() == owningCiv() }
