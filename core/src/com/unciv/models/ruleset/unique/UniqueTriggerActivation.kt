package com.unciv.models.ruleset.unique

import com.unciv.view.GameView
import com.unciv.Constants
import com.unciv.UncivGame
import com.unciv.logic.automation.civilization.NextTurnAutomation
import com.unciv.logic.scripting.LuaAPI
import com.unciv.logic.scripting.LuaScriptManager
import com.unciv.logic.city.City
import com.unciv.logic.civilization.*
import com.unciv.logic.civilization.diplomacy.DiplomacyFlags
import com.unciv.logic.civilization.diplomacy.DiplomaticModifiers
import com.unciv.logic.civilization.managers.PolicyManager
import com.unciv.logic.civilization.managers.ReligionState
import com.unciv.logic.map.HexCoord
import com.unciv.logic.map.mapgenerator.NaturalWonderGenerator
import com.unciv.logic.map.mapgenerator.RiverGenerator
import com.unciv.logic.map.mapunit.MapUnit
import com.unciv.logic.map.tile.Tile
import com.unciv.logic.map.tile.TileNormalizer
import com.unciv.models.UncivSound
import com.unciv.models.ruleset.BeliefType
import com.unciv.models.ruleset.Event
import com.unciv.models.ruleset.Ruleset
import com.unciv.models.ruleset.Variable
import com.unciv.models.ruleset.VariableScope
import com.unciv.models.ruleset.tile.TerrainType
import com.unciv.models.ruleset.tile.TileResource
import com.unciv.models.stats.Stat
import com.unciv.models.stats.Stats
import com.unciv.models.translations.fillPlaceholders
import com.unciv.models.translations.hasPlaceholderParameters
import com.unciv.models.translations.tr
import com.unciv.ui.audio.MusicTrackChooserFlags
import com.unciv.ui.audio.SoundPlayer
import com.unciv.utils.addToMapOfSets
import com.unciv.utils.randomWeighted
import java.util.EnumSet
import yairm210.purity.annotations.Readonly
import kotlin.math.roundToInt
import kotlin.random.Random

// Buildings, techs, policies, ancient ruins and promotions can have 'triggered' effects
object UniqueTriggerActivation {

    /** Tracks already-warned missing Lua function references to prevent log spam at runtime. */
    private val warnedMissingFunctions = HashSet<String>()

    fun triggerUnique(
        unique: Unique,
        city: City,
        notification: String? = null,
        triggerNotificationText: String? = null,
        gameContext: GameContext? = null
    ): Boolean {
        return triggerUnique(unique, city.civ, city, tile = city.getCenterTile(),
            notification = notification, triggerNotificationText = triggerNotificationText, gameContext = gameContext)
    }
    fun triggerUnique(
        unique: Unique,
        unit: MapUnit,
        notification: String? = null,
        triggerNotificationText: String? = null,
        gameContext: GameContext? = null
    ): Boolean {
        return triggerUnique(unique, unit.civ, unit =  unit, tile = unit.currentTile,
            notification = notification, triggerNotificationText = triggerNotificationText, gameContext = gameContext)
    }

    /** @return whether an action was successfully performed
     * Assumes that conditional check has already been performed
     * @param gameContext The context this unique was selected with, carrying the "other party"
     * (e.g. the defender in combat, or the other civ in a trade/war). When null it is rebuilt from
     * the primitives, matching the historical behaviour. */
    fun triggerUnique(
        unique: Unique,
        civInfo: Civilization,
        city: City? = null,
        unit: MapUnit? = null,
        tile: Tile? = city?.getCenterTile() ?: unit?.currentTile,
        notification: String? = null,
        triggerNotificationText: String? = null,
        gameContext: GameContext? = null
    ): Boolean {
        val function = getTriggerFunction(unique, civInfo, city, unit, tile, notification, triggerNotificationText, gameContext) ?: return false
        return function.invoke()
    }

    /** Resolve a parameter as an Int amount.
     *  Tries plain number parsing first, then falls back to Countable expression evaluation.
     *  Returns null only when the parameter can't be resolved. */
    @Readonly
    private fun resolveAmount(param: String, civInfo: Civilization, city: City? = null): Int? {
        return param.toIntOrNull()
            ?: Countables.getCountableAmount(param, GameContext(civInfo, city))
    }

    /** Resolve a parameter as a non-negative Int amount (plain number or Countable expression).
     *  Returns null when it can't be resolved or evaluates negative. */
    @Readonly
    private fun resolveNonNegativeAmount(param: String, gameContext: GameContext): Int? {
        return Countables.getCountableAmount(param, gameContext)?.takeIf { it >= 0 }
    }

    /** The cities a city-scope variable trigger applies to. `in this city` targets the contextual city;
     *  every other city filter targets all matching cities of [civInfo]. */
    @Readonly
    private fun getTargetCitiesForCityVariable(city: City?, civInfo: Civilization, cityFilter: String): List<City> {
        if (cityFilter == "in this city") {
            if (city == null) return emptyList()
            return listOf(city)
        }
        return civInfo.cities.filter { it.matchesFilter(cityFilter) }
    }

    /** The units a unit-scope variable trigger applies to. `this unit` targets the contextual unit;
     *  every other unit filter targets all matching units of [civInfo]. */
    @Readonly
    private fun getTargetUnitsForUnitVariable(unit: MapUnit?, civInfo: Civilization, unitFilter: String): List<MapUnit> {
        if (unitFilter == "this unit") {
            if (unit == null) return emptyList()
            return listOf(unit)
        }
        return civInfo.units.getCivUnits().filter { it.matchesFilter(unitFilter) }.toList()
    }

    /** Check if a parameter is a valid amount (plain number or valid Countable expression) */
    @Readonly
    private fun isValidAmount(param: String, ruleset: Ruleset): Boolean =
        param.toIntOrNull() != null || Countables.getMatching(param, ruleset) != null

    /** @return The action to be performed if possible, else null
     * This is so the unit actions can be displayed as "disabled" if they won't actually do anything
     * Even if the action itself is performable, there are still cases where it can fail -
     *   for example unit placement - which is why the action itself needs to return Boolean to indicate success */
    fun getTriggerFunction(
        unique: Unique,
        civInfo: Civilization,
        city: City? = null,
        unit: MapUnit? = null,
        tile: Tile? = city?.getCenterTile() ?: unit?.currentTile,
        notification: String? = null,
        triggerNotificationText: String? = null,
        providedGameContext: GameContext? = null
    ): (()->Boolean)? {

        val relevantCity by lazy {
            city?: tile?.getCity()
        }
        @Readonly fun getApplicableCities(cityFilter: String) =
            if (cityFilter == "in this city") sequenceOf(relevantCity).filterNotNull()
            else civInfo.cities.asSequence().filter { it.matchesFilter(cityFilter) }

        val timingConditional = unique.getModifiers(UniqueType.ConditionalTimedUnique).firstOrNull()
        if (timingConditional != null) {
            return {
                civInfo.temporaryUniques.add(TemporaryUnique(unique, timingConditional.params[0].toInt()))
                if (unique.type in setOf(UniqueType.ProvidesResources, UniqueType.ConsumesResources, UniqueType.StatPercentFromObjectToResource))
                    civInfo.cache.updateCivResources()
                true
            }
        }

        val gameContext = providedGameContext ?: GameContext(civInfo, city, unit, tile)
        val rng = gameContext.stateBasedRandom("UniqueTriggerActivation.getTriggerFunction", unique.text.hashCode())

        val chosenCity = relevantCity ?:
            civInfo.cities.firstOrNull { it.isCapital() }

        val tileBasedRandom =
            if (tile != null) Random(tile.position.hashCode())
            else Random(-550) // Very random indeed
        val ruleset = civInfo.gameInfo.ruleset

        when (unique.type) {
            UniqueType.TriggerEvent -> {
                val event = ruleset.events[unique.params[0]] ?: return null
                val choices = event.getMatchingChoices(gameContext)
                    ?: return null
                if (choices.isEmpty()) return null
                if (civInfo.isAI() || event.presentation == Event.Presentation.None) return {
                    // Trigger Event's own triggerable uniques (e.g. TriggerLuaFunction)
                    for (eventUnique in event.uniqueObjects) {
                        if (eventUnique.isTriggerable && eventUnique.conditionalsApply(gameContext))
                            triggerUnique(eventUnique, civInfo, city, unit, tile, notification, triggerNotificationText)
                    }
                    val choice = choices.toList().randomWeighted(rng) { it.getWeightForAiDecision(gameContext) }
                    choice.triggerChoice(civInfo, unit)
                }
                if (event.presentation == Event.Presentation.Alert) return {
                    // Trigger Event's own triggerable uniques (e.g. TriggerLuaFunction)
                    for (eventUnique in event.uniqueObjects) {
                        if (eventUnique.isTriggerable && eventUnique.conditionalsApply(gameContext))
                            triggerUnique(eventUnique, civInfo, city, unit, tile, notification, triggerNotificationText)
                    }
                    /** See [com.unciv.ui.screens.worldscreen.AlertPopup.addEvent] for the deserializing of this string to the context */
                    var eventText = event.name
                    if (unit != null) eventText += Constants.stringSplitCharacter + "unitId=" + unit.id
                    civInfo.popupAlerts.add(PopupAlert(AlertType.Event, eventText))
                    true
                }
                // if (event.presentation == Event.Presentation.Floating) return { //todo: Park them in a Queue in GameInfo???
                throw NotImplementedError("Event ${event.name} has presentation type ${event.presentation} which is not implemented for use via TriggerEvent")
            }

            UniqueType.TriggerLuaFunction -> {
                val luaRef = unique.params[0]
                val rawParam = unique.params.getOrElse(1) { "" }
                val (modName, functionName) = LuaScriptManager.parseLuaRef(luaRef)
                val (foundMod, luaFunc) = LuaScriptManager.getFunction(modName, functionName) ?: run {
                    if (warnedMissingFunctions.add(luaRef))
                        com.unciv.utils.Log.error("TriggerLuaFunction: Lua function '$functionName' not found (mod: '$modName', ref: '$luaRef')")
                    return null
                }
                return {
                    val resolvedParam = LuaScriptManager.resolveCountablesInString(rawParam, gameContext)
                    val ctx = LuaAPI.buildContext(civInfo, city, unit, tile, resolvedParam, gameContext, foundMod)
                    var success = false
                    LuaScriptManager.callFunction(luaFunc, ctx, civInfo, functionName, onSuccess = { success = it }, modName = foundMod)
                    success
                }
            }

            UniqueType.MarkTutorialComplete -> return {
                UncivGame.Current.settings.addCompletedTutorialTask(unique.params[0])
                true
            }

            UniqueType.PlaySound -> {
                if (civInfo.isAIOrAutoPlaying()) return null
                val soundName = unique.params[0]
                if (soundName.isEmpty()) return null
                val sound = UncivSound(soundName)
                SoundPlayer.get(sound) ?: return null
                return {
                    SoundPlayer.play(sound)
                    true
                }
            }
            UniqueType.ChooseMusic -> {
                if (civInfo.isAIOrAutoPlaying()) return null
                val prefix = unique.params[0].let {
                    if (it.equals("this civ", true)) civInfo.civID
                    else it
                }
                val suffixes = unique.params[1].split(',').map { it.trim() }
                val flags = unique.params[2].split(',')
                    .mapNotNull { param -> MusicTrackChooserFlags.entries.firstOrNull { it.name.equals(param.trim(), true) } }
                    .toCollection(EnumSet.noneOf(MusicTrackChooserFlags::class.java))
                return {
                    UncivGame.Current.musicController.chooseTrack(prefix, suffixes, flags)
                    true
                }
            }

            UniqueType.GetLeaderTitle -> {
                if (!civInfo.isMajorCiv) return null
                return {
                    civInfo.leaderTitle = unique.params[0]
                    if (notification != null)
                        civInfo.addNotification(notification, NotificationCategory.Diplomacy, NotificationIcon.Diplomacy)
                    true
                }
            }

            UniqueType.OneTimeFreeUnit -> {
                val unitName = unique.params[0]
                val baseUnit = ruleset.units[unitName] ?: return null
                val civUnit = civInfo.getEquivalentUnit(baseUnit)
                if (civUnit.isCityFounder() && civInfo.isOneCityChallenger())
                    return null

                val limit = civUnit.getMatchingUniques(UniqueType.MaxNumberBuildable)
                    .mapNotNull { Countables.getCountableAmount(it.params[0], gameContext) }.minOrNull()
                if (limit != null && limit <= civInfo.units.getCivUnits().count { it.name == civUnit.name })
                    return null

                fun placeUnit(): Boolean {
                    val placedUnit = when {
                        // Set unit at city if there's an explict city or if there's no tile to set at
                        relevantCity != null || (tile == null && civInfo.cities.isNotEmpty()) ->
                            civInfo.units.addUnit(civUnit, chosenCity) ?: return false
                        // Else set the unit at the given tile
                        tile != null -> civInfo.units.placeUnitNearTile(tile.position, civUnit) ?: return false
                        // Else set unit unit near other units if we have no cities
                        civInfo.units.getCivUnits().any() ->
                            civInfo.units.placeUnitNearTile(civInfo.units.getCivUnits().first().currentTile.position, civUnit) ?: return false

                        else -> return false
                    }
                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "Gained [1] [${civUnit.name}] unit(s)"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(
                            notificationText,
                            MapUnitAction(placedUnit),
                            NotificationCategory.Units,
                            placedUnit.name
                        )
                    return true
                }
                return { placeUnit() }
            }

            UniqueType.OneTimeAmountFreeUnits -> {
                val unitName = unique.params[1]
                val baseUnit = ruleset.units[unitName] ?: return null
                val civUnit = civInfo.getEquivalentUnit(baseUnit)
                if (civUnit.isCityFounder() && civInfo.isOneCityChallenger())
                    return null

                val limit = civUnit.getMatchingUniques(UniqueType.MaxNumberBuildable)
                    .map { resolveAmount(it.params[0], civInfo, city) ?: 0 }.minOrNull()
                val unitCount = civInfo.units.getCivUnits().count { it.name == civUnit.name }
                val amountFromTriggerable = resolveAmount(unique.params[0], civInfo, city) ?: return null
                val actualAmount = when {
                    limit == null -> amountFromTriggerable
                    amountFromTriggerable + unitCount > limit -> limit - unitCount
                    else -> amountFromTriggerable
                }

                if (actualAmount <= 0) return null

                fun placeUnits(): Boolean {
                    val placedUnits: MutableList<MapUnit> = mutableListOf()
                    repeat(actualAmount) {
                        val placedUnit = when {
                            // Set unit at city if there's an explict city or if there's no tile to set at
                            relevantCity != null || (tile == null && civInfo.cities.isNotEmpty()) ->
                                civInfo.units.addUnit(civUnit, chosenCity)
                            // Else set the unit at the given tile
                            tile != null -> civInfo.units.placeUnitNearTile(tile.position, civUnit)
                            // Else set new unit near other units if we have no cities
                            civInfo.units.getCivUnits().any() ->
                                civInfo.units.placeUnitNearTile(civInfo.units.getCivUnits().first().currentTile.position, civUnit)

                            else -> null
                        }
                        if (placedUnit != null) placedUnits += placedUnit
                    }
                    if (placedUnits.isEmpty()) return false

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "Gained [${placedUnits.size}] [${civUnit.name}] unit(s)"
                    )

                    if (notificationText != null)
                        civInfo.addNotification(
                            notificationText,
                            MapUnitAction(placedUnits),
                            NotificationCategory.Units,
                            civUnit.name
                        )
                    return true
                }
                return { placeUnits() }
            }

            UniqueType.OneTimeRebel -> {
                val barbarians = civInfo.gameInfo.getCivilizationOrNull(Constants.barbarians)
                    ?: return null // Barbs can be deselected as new-game option
                val unitName = unique.params[0]
                val baseUnit = ruleset.units[unitName] ?: return null
                val civUnit = civInfo.getEquivalentUnit(baseUnit)
                if (civUnit.isCityFounder() && civInfo.isOneCityChallenger())
                    return null

                // Choose a city as the placement anchor: use the relevant city if available, otherwise the first city
                val placementCity = relevantCity ?: civInfo.cities.firstOrNull() ?: return null

                fun placeUnit(): Boolean {
                    val placedUnit = civInfo.gameInfo.tileMap.placeUnitNearTile(
                        placementCity.getCenterTile().position,
                        baseUnit,
                        barbarians
                    ) ?: return false

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "[1] [${civUnit.name}] has rebelled against us!"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(
                            notificationText,
                            MapUnitAction(placedUnit),
                            NotificationCategory.Units,
                            placedUnit.name
                        )
                    return true
                }
                return { placeUnit() }
            }
            UniqueType.OneTimeAmountRebels -> {
                val barbarians = civInfo.gameInfo.getCivilizationOrNull(Constants.barbarians)
                    ?: return null // Barbs can be deselected as new-game option
                val unitName = unique.params[1]
                val baseUnit = ruleset.units[unitName] ?: return null
                val civUnit = civInfo.getEquivalentUnit(baseUnit)
                if (civUnit.isCityFounder() && civInfo.isOneCityChallenger())
                    return null

                // Existing limit logic (based on the number of similar units the civ already owns)
                val limit = civUnit.getMatchingUniques(UniqueType.MaxNumberBuildable)
                    .map { resolveAmount(it.params[0], civInfo, city) ?: 0 }.minOrNull()
                val unitCount = civInfo.units.getCivUnits().count { it.name == civUnit.name }
                val amountFromTriggerable = resolveAmount(unique.params[0], civInfo, city) ?: return null
                val actualAmount = when {
                    limit == null -> amountFromTriggerable
                    amountFromTriggerable + unitCount > limit -> limit - unitCount
                    else -> amountFromTriggerable
                }

                if (actualAmount <= 0) return null

                // Choose a city as the placement anchor
                val placementCity = relevantCity ?: civInfo.cities.firstOrNull() ?: return null

                fun placeUnits(): Boolean {
                    val placedUnits = mutableListOf<MapUnit>()
                    repeat(actualAmount) {
                        val placedUnit = civInfo.gameInfo.tileMap.placeUnitNearTile(
                            placementCity.getCenterTile().position,
                            baseUnit,
                            barbarians
                        )
                        if (placedUnit != null) placedUnits += placedUnit
                    }
                    if (placedUnits.isEmpty()) return false

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "[${placedUnits.size}] [${civUnit.name}] unit(s) have rebelled against us!"
                    )

                    if (notificationText != null)
                        civInfo.addNotification(
                            notificationText,
                            MapUnitAction(placedUnits),
                            NotificationCategory.Units,
                            civUnit.name
                        )
                    return true
                }
                return { placeUnits() }
            }

            UniqueType.OneTimeFreeUnitRuins -> {
                val unitName = unique.params[0]
                val baseUnit = ruleset.units[unitName] ?: return null
                var civUnit = civInfo.getEquivalentUnit(baseUnit)
                if (civUnit.isCityFounder() && civInfo.isOneCityChallenger()) {
                     val replacementUnit = ruleset.units.values
                         .firstOrNull {
                             it.getMatchingUniques(UniqueType.BuildImprovements, GameContext.IgnoreConditionals)
                                .any { unique -> unique.params[0] == "Land" }
                         } ?: return null
                    civUnit = civInfo.getEquivalentUnit(replacementUnit.name)
                }

                fun placeUnit(): Boolean {
                    val rng = (unit?.cache?.state ?: civInfo.state).stateBasedRandom("UniqueTriggerActivation.getTriggerFunction") 
                    val placingTile =
                        tile ?: civInfo.cities.random(rng).getCenterTile()
                    val placedUnit = civInfo.units.placeUnitNearTile(placingTile.position, civUnit.name)
                    if (notification != null && placedUnit != null) {
                        val notificationText =
                            if (notification.hasPlaceholderParameters())
                                notification.fillPlaceholders(unique.params[0])
                            else notification
                        civInfo.addNotification(
                            notificationText,
                            sequence {
                                yield(MapUnitAction(placedUnit))
                                yieldAll(LocationAction(tile?.position))
                            },
                            NotificationCategory.Units,
                            placedUnit.name
                        )
                    }
                    return placedUnit != null
                }

                return {placeUnit()}
            }

            UniqueType.OneTimeFreePolicy -> {
                // spectators get all techs at start of game, and if (in a mod) a tech gives a free policy, the game gets stuck on the policy picker screen
                if (civInfo.isSpectator) return null

                return {
                    civInfo.policies.freePolicies++

                    val notificationText = getNotificationText(notification, triggerNotificationText,
                        "You may choose a free Policy")
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, PolicyAction(), NotificationCategory.General, NotificationIcon.Culture)
                    true
                }
            }
            UniqueType.OneTimeAmountFreePolicies -> {
                if (civInfo.isSpectator) return null
                val newFreePolicies = resolveAmount(unique.params[0], civInfo, city) ?: return null

                return {
                    civInfo.policies.freePolicies += newFreePolicies

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You may choose [$newFreePolicies] free Policies"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, PolicyAction(), NotificationCategory.General, NotificationIcon.Culture)
                    true
                }
            }
            UniqueType.OneTimeAdoptPolicyOrBelief -> {
                val name = unique.params[0]
                val policy = civInfo.gameInfo.ruleset.policies[name]
                val belief = civInfo.gameInfo.ruleset.beliefs[name]
                when {
                    policy != null && !civInfo.policies.isAdopted(name) -> return {
                        civInfo.policies.freePolicies++
                        civInfo.policies.adopt(policy)
                        getNotificationText(notification, triggerNotificationText, "You gain the [$name] Policy")?.let {
                            civInfo.addNotification(it, PolicyAction(name), NotificationCategory.General, NotificationIcon.Culture)
                        }
                        true
                    }
                    belief != null && civInfo.religionManager.religion?.hasBelief(name) == false -> return {
                        civInfo.religionManager.chooseBeliefs(listOf(belief))
                        getNotificationText(notification, triggerNotificationText, "You gain the [$name] Belief")?.let {
                            civInfo.addNotification(it, NotificationCategory.Religion, NotificationIcon.Faith)
                        }
                        true
                    }
                    else -> return null
                }
            }

            UniqueType.OneTimeRemovePolicy -> {
                val policyFilter = unique.params[0]
                val policiesToRemove = civInfo.policies
                    .getAdoptedPoliciesMatching(policyFilter, gameContext, forRemoval = true)
                if (policiesToRemove.none()) return null

                return {
                    for (policy in policiesToRemove) {
                        civInfo.policies.removePolicy(policy)

                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You lose the [${policy.name}] Policy"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, PolicyAction(policy.name), NotificationCategory.General, NotificationIcon.Culture)
                    }
                    true
                }
            }
            UniqueType.OneTimeRemovePolicyRefund -> {
                val policyFilter = unique.params[0]
                val policiesToRemove = civInfo.policies
                    .getAdoptedPoliciesMatching(policyFilter, gameContext, forRemoval = true)
                if (policiesToRemove.none()) return null

                val refundPercentage = resolveAmount(unique.params[1], civInfo, city) ?: 0
                val policiesToRemoveMap = civInfo.policies.getCultureRefundMap(policiesToRemove, refundPercentage)

                return {
                    for (policy in policiesToRemoveMap) {
                        val effectNotificationText = if (policy.value == PolicyManager.FREE_POLICY_MARKER) {
                            civInfo.policies.removePolicy(policy.key, assumeWasFree = true)
                            civInfo.policies.freePolicies++
                            "You lose the [${policy.key.name}] Policy. A free policy has been refunded"
                        } else {
                            civInfo.policies.removePolicy(policy.key)
                            civInfo.policies.addCulture(policy.value)
                            "You lose the [${policy.key.name}] Policy. [${policy.value}] Culture has been refunded"
                        }
                        val notificationText =
                            getNotificationText(notification, triggerNotificationText, effectNotificationText)
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, PolicyAction(policy.key.name), NotificationCategory.General, NotificationIcon.Culture)
                    }
                    true
                }
            }

            UniqueType.OneTimeEnterGoldenAge, UniqueType.OneTimeEnterGoldenAgeTurns -> {
                return {
                    if (unique.type == UniqueType.OneTimeEnterGoldenAgeTurns)
                        civInfo.goldenAges.enterGoldenAge(resolveAmount(unique.params[0], civInfo, city) ?: 10)
                    else civInfo.goldenAges.enterGoldenAge()

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You enter a Golden Age"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, NotificationIcon.Happiness)
                    true
                }
            }

            UniqueType.OneTimeEndGoldenAge -> {
                if (!civInfo.goldenAges.isGoldenAge()) return null
                return {
                    civInfo.goldenAges.endGoldenAge()
                    true
                }
            }

            UniqueType.OneTimeFreeGreatPerson -> {
                if (civInfo.isSpectator) return null
                return {
                    civInfo.greatPeople.freeGreatPeople++
                    // Anyone an idea for a good icon?
                    if (notification != null)
                        civInfo.addNotification(notification, NotificationCategory.General)

                    if (civInfo.isAI() || UncivGame.Current.worldScreen?.autoPlay?.isAutoPlayingAndFullAutoPlayAI() == true) {
                        NextTurnAutomation.chooseGreatPerson(GameView(civInfo.gameInfo, civInfo).civView)
                    }
                    true
                }
            }

            UniqueType.OneTimeGainPopulation -> {
                val applicableCities = getApplicableCities(unique.params[1])
                if (applicableCities.none()) return null
                return {
                    for (applicableCity in applicableCities) {
                        applicableCity.population.addPopulation(resolveAmount(unique.params[0], civInfo, city) ?: 0)
                    }
                    if (notification != null)
                        civInfo.addNotification(
                            notification,
                            LocationAction(applicableCities.map { it.location.toHexCoord() }),
                            NotificationCategory.Cities,
                            NotificationIcon.Population
                        )
                    true
                }
            }
            UniqueType.OneTimeGainPopulationRandomCity -> {
                if (civInfo.cities.isEmpty()) return null
                return {
                    val randomCity = civInfo.cities.random(tileBasedRandom)
                    randomCity.population.addPopulation(resolveAmount(unique.params[0], civInfo, city) ?: 0)
                    if (notification != null) {
                        val notificationText =
                            if (notification.hasPlaceholderParameters())
                                notification.fillPlaceholders(randomCity.name)
                            else notification
                        civInfo.addNotification(
                            notificationText,
                            LocationAction(randomCity.location.toHexCoord(), tile?.position),
                            NotificationCategory.Cities,
                            NotificationIcon.Population
                        )
                    }
                    true
                }
            }

            UniqueType.OneTimeFreeTech -> {
                if (civInfo.isSpectator) return null
                return {
                    civInfo.tech.freeTechs += 1
                    if (notification != null)
                        civInfo.addNotification(notification, NotificationCategory.General, NotificationIcon.Science)
                    true
                }
            }
            UniqueType.OneTimeAmountFreeTechs -> {
                if (civInfo.isSpectator) return null
                return {
                    civInfo.tech.freeTechs += resolveAmount(unique.params[0], civInfo, city) ?: 0
                    if (notification != null)
                        civInfo.addNotification(notification, NotificationCategory.General, NotificationIcon.Science)
                    true
                }
            }
            UniqueType.OneTimeFreeTechRuins -> {
                val researchableTechsFromThatEra = ruleset.technologies.values
                    .filter {
                        (it.era(ruleset)?.matchesFilter(unique.params[1], gameContext) == true) &&
                        civInfo.tech.canBeResearched(it.name)
                    }
                if (researchableTechsFromThatEra.isEmpty()) return null

                return {
                    val techsToResearch = researchableTechsFromThatEra.shuffled(tileBasedRandom)
                        .take(resolveAmount(unique.params[0], civInfo, city) ?: 0)
                    for (tech in techsToResearch)
                        civInfo.tech.addTechnology(tech.name)

                    if (notification != null) {
                        val notificationText =
                            if (notification.hasPlaceholderParameters())
                                notification.fillPlaceholders(*(techsToResearch.map { it.name }
                                    .toTypedArray()))
                            else notification
                        // Notification click for first tech only, supporting multiple adds little value.
                        // Relies on RulesetValidator catching <= 0!
                        val notificationActions: Sequence<NotificationAction> =
                            LocationAction(tile?.position) + TechAction(techsToResearch.first().name)
                        civInfo.addNotification(
                            notificationText, notificationActions,
                            NotificationCategory.General, NotificationIcon.Science
                        )
                    }
                    true
                }
            }
            UniqueType.OneTimeDiscoverTech -> {
                val techName = unique.params[0]
                if (civInfo.tech.isResearched(techName)) return null

                return {
                    civInfo.tech.addTechnology(techName)
                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You have discovered the secrets of [$techName]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, TechAction(techName), NotificationCategory.General, NotificationIcon.Science)
                    true
                }
            }

            UniqueType.OneTimeProvideResources -> {
                val resourceName = unique.params[1]
                val resource = ruleset.tileResources[resourceName]
                if (resource != null) {
                    if (!resource.isStockpiled) return null
                    return {
                        val amount = resolveAmount(unique.params[0], civInfo, city) ?: 0
                        if (city != null) city.gainStockpiledResource(resource, amount)
                        else civInfo.gainStockpiledResource(resource, amount)

                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have gained [$amount] [$resourceName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, resourceName)
                        true
                    }
                }
                val variable = ruleset.variables[resourceName] ?: return null
                if (variable.resolvedScope != VariableScope.Civ || !variable.isAvailableTo(civInfo)) return null
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    (relevantCity?.civ ?: civInfo).addVariable(variable.name, amount)

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You have gained [$amount] [$resourceName]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, resourceName)
                    true
                }
            }

            UniqueType.OneTimeConsumeResources -> {
                val resourceName = unique.params[1]
                val resource = ruleset.tileResources[resourceName]
                if (resource != null) {
                    if (!resource.isStockpiled) return null
                    return {
                        val amount = resolveAmount(unique.params[0], civInfo, city) ?: 0
                        if (city != null) city.gainStockpiledResource(resource, -amount)
                        else civInfo.gainStockpiledResource(resource, -amount)

                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have lost [$amount] [$resourceName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, resourceName)
                        true
                    }
                }
                val variable = ruleset.variables[resourceName] ?: return null
                if (variable.resolvedScope != VariableScope.Civ || !variable.isAvailableTo(civInfo)) return null
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    (relevantCity?.civ ?: civInfo).addVariable(variable.name, -amount)

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You have lost [$amount] [$resourceName]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, resourceName)
                    true
                }
            }

            UniqueType.OneTimeGainResource -> {
                val resourceName = unique.params[1]
                val resource = ruleset.getGameResource(resourceName) ?: return null
                if (resource is TileResource && !resource.isStockpiled) return null
                if (resource is Variable &&
                    (resource.resolvedScope != VariableScope.Civ || !resource.isAvailableTo(civInfo))) return null

                return {
                    var amount = resolveAmount(unique.params[0], civInfo, city) ?: 0
                    if (unique.isModifiedByGameSpeed()) {
                        amount = if (resource is Stat) (amount * civInfo.gameInfo.speed.statCostModifiers[resource]!!).roundToInt()
                        else (amount * civInfo.gameInfo.speed.modifier).roundToInt()
                    }
                    city?.addGameResource(resource, amount) ?: civInfo.addGameResource(resource, amount)

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You have gained [$amount] [$resourceName]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, resourceName)
                    true
                }
            }

            UniqueType.OneTimeSetStockpile -> {
                val resourceName = unique.params[0]
                val resource = ruleset.getGameResource(resourceName) ?: return null
                if (resource is TileResource && !resource.isStockpiled) return null
                if (resource is Variable &&
                    (resource.resolvedScope != VariableScope.Civ || !resource.isAvailableTo(civInfo))) return null

                val gameContext = GameContext(civInfo, relevantCity)
                val countableResult = Countables.getCountableAmount(unique.params[1], gameContext) ?: return null

                return {
                    var amountRequired = countableResult
                    if (unique.isModifiedByGameSpeed()) {
                        amountRequired = if (resource is Stat) (amountRequired * civInfo.gameInfo.speed.statCostModifiers[resource]!!).roundToInt()
                        else (amountRequired * civInfo.gameInfo.speed.modifier).roundToInt()
                    }
                    if (relevantCity != null){
                        val currentAmount = relevantCity!!.getGameResource(resource)
                        val missingAmount = amountRequired - currentAmount
                        relevantCity!!.addGameResource(resource, missingAmount)
                    }
                    else {
                        val currentAmount = civInfo.getGameResource(resource)
                        val missingAmount = amountRequired - currentAmount
                        civInfo.addGameResource(resource, missingAmount)
                    }

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "[$resourceName] has been set to [$amountRequired]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, resourceName)
                    true
                }
            }
            UniqueType.OneTimeProvideCityVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.City || !variable.isAvailableTo(civInfo)) return null
                val cityFilter = unique.params[2]
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    val targetCities = getTargetCitiesForCityVariable(relevantCity, civInfo, cityFilter)
                    if (targetCities.isEmpty()) false
                    else {
                        targetCities.forEach { it.addVariable(variable.name, amount) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have gained [$amount] [$variableName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeConsumeCityVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.City || !variable.isAvailableTo(civInfo)) return null
                val cityFilter = unique.params[2]
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    val targetCities = getTargetCitiesForCityVariable(relevantCity, civInfo, cityFilter)
                    if (targetCities.isEmpty()) false
                    else {
                        targetCities.forEach { it.addVariable(variable.name, -amount) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have lost [$amount] [$variableName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeGainCityVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.City || !variable.isAvailableTo(civInfo)) return null
                val cityFilter = unique.params[2]
                return {
                    var amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    if (unique.isModifiedByGameSpeed())
                        amount = (amount * civInfo.gameInfo.speed.modifier).roundToInt()
                    val targetCities = getTargetCitiesForCityVariable(relevantCity, civInfo, cityFilter)
                    if (targetCities.isEmpty()) false
                    else {
                        targetCities.forEach { it.addVariable(variable.name, amount) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have gained [$amount] [$variableName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeSetCityVariable -> {
                val variableName = unique.params[0]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.City || !variable.isAvailableTo(civInfo)) return null
                val cityFilter = unique.params[2]
                val gameContext = GameContext(civInfo, relevantCity)
                val countableResult = Countables.getCountableAmount(unique.params[1], gameContext) ?: return null
                return {
                    var amountRequired = countableResult
                    if (unique.isModifiedByGameSpeed())
                        amountRequired = (amountRequired * civInfo.gameInfo.speed.modifier).roundToInt()
                    val targetCities = getTargetCitiesForCityVariable(relevantCity, civInfo, cityFilter)
                    if (targetCities.isEmpty()) false
                    else {
                        targetCities.forEach { it.setVariable(variable.name, amountRequired) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "[$variableName] has been set to [$amountRequired]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeProvideUnitVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Unit || !variable.isAvailableTo(civInfo)) return null
                val unitFilter = unique.params[2]
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    val targetUnits = getTargetUnitsForUnitVariable(unit, civInfo, unitFilter)
                    if (targetUnits.isEmpty()) false
                    else {
                        targetUnits.forEach { it.addVariable(variable.name, amount) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have gained [$amount] [$variableName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeConsumeUnitVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Unit || !variable.isAvailableTo(civInfo)) return null
                val unitFilter = unique.params[2]
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    val targetUnits = getTargetUnitsForUnitVariable(unit, civInfo, unitFilter)
                    if (targetUnits.isEmpty()) false
                    else {
                        targetUnits.forEach { it.addVariable(variable.name, -amount) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have lost [$amount] [$variableName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeGainUnitVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Unit || !variable.isAvailableTo(civInfo)) return null
                val unitFilter = unique.params[2]
                return {
                    var amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    if (unique.isModifiedByGameSpeed())
                        amount = (amount * civInfo.gameInfo.speed.modifier).roundToInt()
                    val targetUnits = getTargetUnitsForUnitVariable(unit, civInfo, unitFilter)
                    if (targetUnits.isEmpty()) false
                    else {
                        targetUnits.forEach { it.addVariable(variable.name, amount) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "You have gained [$amount] [$variableName]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeSetUnitVariable -> {
                val variableName = unique.params[0]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Unit || !variable.isAvailableTo(civInfo)) return null
                val unitFilter = unique.params[2]
                val gameContext = GameContext(civInfo, relevantCity, unit)
                val countableResult = Countables.getCountableAmount(unique.params[1], gameContext) ?: return null
                return {
                    var amountRequired = countableResult
                    if (unique.isModifiedByGameSpeed())
                        amountRequired = (amountRequired * civInfo.gameInfo.speed.modifier).roundToInt()
                    val targetUnits = getTargetUnitsForUnitVariable(unit, civInfo, unitFilter)
                    if (targetUnits.isEmpty()) false
                    else {
                        targetUnits.forEach { it.setVariable(variable.name, amountRequired) }
                        val notificationText = getNotificationText(
                            notification, triggerNotificationText,
                            "[$variableName] has been set to [$amountRequired]"
                        )
                        if (notificationText != null)
                            civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                        true
                    }
                }
            }

            UniqueType.OneTimeProvideGlobalVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Global) return null
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    civInfo.gameInfo.addVariable(variable.name, amount)

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You have gained [$amount] [$variableName]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                    true
                }
            }

            UniqueType.OneTimeConsumeGlobalVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Global) return null
                return {
                    val amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    civInfo.gameInfo.addVariable(variable.name, -amount)

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You have lost [$amount] [$variableName]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                    true
                }
            }

            UniqueType.OneTimeGainGlobalVariable -> {
                val variableName = unique.params[1]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Global) return null
                return {
                    var amount = resolveAmount(unique.params[0], civInfo, relevantCity) ?: 0
                    if (unique.isModifiedByGameSpeed())
                        amount = (amount * civInfo.gameInfo.speed.modifier).roundToInt()
                    civInfo.gameInfo.addVariable(variable.name, amount)

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "You have gained [$amount] [$variableName]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                    true
                }
            }

            UniqueType.OneTimeSetGlobalVariable -> {
                val variableName = unique.params[0]
                val variable = ruleset.variables[variableName] ?: return null
                if (variable.resolvedScope != VariableScope.Global) return null
                val gameContext = GameContext(civInfo, relevantCity)
                val countableResult = Countables.getCountableAmount(unique.params[1], gameContext) ?: return null
                return {
                    var amountRequired = countableResult
                    if (unique.isModifiedByGameSpeed())
                        amountRequired = (amountRequired * civInfo.gameInfo.speed.modifier).roundToInt()
                    civInfo.gameInfo.setVariable(variable.name, amountRequired)

                    val notificationText = getNotificationText(
                        notification, triggerNotificationText,
                        "[$variableName] has been set to [$amountRequired]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, NotificationCategory.General, variableName)
                    true
                }
            }

            UniqueType.UnitsGainPromotion -> {
                val filter = unique.params[0]
                val promotionName = unique.params[1]
                val promotion = ruleset.unitPromotions[promotionName] ?: return null

                val unitsToPromote = civInfo.units.getCivUnits()
                    .filter {
                        it.matchesFilter(filter) && (it.type.name in promotion.unitTypes || promotion.unitTypes.isEmpty())
                    }.toList()
                if (unitsToPromote.isEmpty()) return null

                return {
                    val promotedUnits: MutableList<MapUnit> = mutableListOf()
                    for (civUnit in unitsToPromote) {
                        if (promotionName in civUnit.promotions.promotions) continue
                        civUnit.promotions.addPromotion(promotionName, isFree = true)
                        promotedUnits += civUnit
                    }

                    if (notification != null) {
                        civInfo.addNotification(
                            notification,
                            MapUnitAction(promotedUnits),
                            NotificationCategory.Units,
                            promotionName
                        )
                    }
                    true
                }
            }

            /**
             * The mechanics for granting great people are wonky, but basically the following happens:
             * Based on the game speed, a timer with some amount of turns is set, 40 on regular speed
             * Every turn, 1 is subtracted from this timer, as long as you have at least 1 city state ally
             * So no, the number of city-state allies does not matter for this. You have a global timer for all of them combined.
             * If the timer reaches the amount of city-state allies you have (or 10, whichever is lower), it is reset.
             * You will then receive a random great person from a random city-state you are allied to
             * The very first time after acquiring this policy, the timer is set to half of its normal value
             * This is the basics, and apart from this, there is some randomness in the exact turn count, but I don't know how much
             * There is surprisingly little information findable online about this policy, and the civ 5 source files are
             *  also quite tough to search through, so this might all be incorrect.
             * For now this mechanic seems decent enough that this is fine.
             * Note that the way this is implemented now, this unique does NOT stack
             * I could parametrize the 'Allied' of the Unique text, but eh.
             */
            UniqueType.CityStateCanGiftGreatPeople -> {
                return {
                    civInfo.addFlag(
                        CivFlags.CityStateGreatPersonGift.name,
                        civInfo.cityStateFunctions.turnsForGreatPersonFromCityState() / 2
                    )
                    if (notification != null)
                        civInfo.addNotification(notification, NotificationCategory.Diplomacy, NotificationIcon.CityState)
                    true
                }
            }

            UniqueType.OneTimeGainStat -> {
                val stat = Stat.safeValueOf(unique.params[1]) ?: return null

                if (stat !in Stat.statsWithCivWideField
                    || !isValidAmount(unique.params[0], civInfo.gameInfo.ruleset)
                ) return null

                return {
                    var statAmount = resolveAmount(unique.params[0], civInfo, city) ?: 0
                    if (unique.isModifiedByGameSpeed()) statAmount = (statAmount * civInfo.gameInfo.speed.statCostModifiers[stat]!!).roundToInt()

                    val stats = Stats().add(stat, statAmount.toFloat())
                    civInfo.addStats(stats)

                    val filledNotification = if (notification != null && notification.hasPlaceholderParameters())
                        notification.fillPlaceholders(statAmount.tr())
                    else notification

                    val notificationText = getNotificationText(
                        filledNotification, triggerNotificationText,
                        "Gained [${stats.toStringForNotifications()}]"
                    )
                    if (notificationText != null)
                        civInfo.addNotification(notificationText, LocationAction(tile?.position), NotificationCategory.General, stat.notificationIcon)
                    true
                }
            }

            UniqueType.OneTimeGainStatRange -> {
                val stat = Stat.safeValueOf(unique.params[2]) ?: return null

                if (stat !in Stat.statsWithCivWideField
                    || !isValidAmount(unique.params[0], civInfo.gameInfo.ruleset)
                    || !isValidAmount(unique.params[1], civInfo.gameInfo.ruleset)
                ) return null


                val amountLow = resolveAmount(unique.params[0], civInfo, city) ?: return null
                val amountHigh = resolveAmount(unique.params[1], civInfo, city) ?: return null
                // Inclusive range like upstream (includes upper bound, safe for equal bounds),
                // while keeping CN's countable parameter support via resolveAmount
                val randomValue = (minOf(amountLow, amountHigh)..maxOf(amountLow, amountHigh)).random(tileBasedRandom)
                val finalStatAmount = if (unique.isModifiedByGameSpeed()) (randomValue * civInfo.gameInfo.speed.statCostModifiers[stat]!!).roundToInt()
                                            else randomValue

                return {
                    val stats = Stats().add(stat, finalStatAmount.toFloat())
                    civInfo.addStats(stats)

                    val filledNotification = if (notification != null && notification.hasPlaceholderParameters())
                        notification.fillPlaceholders(finalStatAmount.tr())
                    else notification

                    val notificationText = getNotificationText(
                        filledNotification, triggerNotificationText,
                        "Gained [${stats.toStringForNotifications()}]"
                    )

                    if (notificationText != null)
                        civInfo.addNotification(notificationText, LocationAction(tile?.position), NotificationCategory.General, stat.notificationIcon)
                    true
                }
            }
            UniqueType.OneTimeGainPantheon -> {
                if (civInfo.religionManager.religionState != ReligionState.None) return null
                val gainedFaith = civInfo.religionManager.faithForPantheon(2)
                if (gainedFaith == 0) return null

                return {
                    civInfo.addStat(Stat.Faith, gainedFaith)

                    if (notification != null) {
                        val notificationText =
                            if (notification.hasPlaceholderParameters())
                                notification.fillPlaceholders(gainedFaith.tr())
                            else notification
                        civInfo.addNotification(notificationText, LocationAction(tile?.position), NotificationCategory.Religion, NotificationIcon.Faith)
                    }
                    true
                }
            }
            UniqueType.OneTimeGainProphet -> {
                if (civInfo.religionManager.getGreatProphetEquivalent() == null) return null
                val gainedFaith =
                    (civInfo.religionManager.faithForNextGreatProphet() * (unique.params[0].toFloat() / 100f)).toInt()
                if (gainedFaith == 0) return null

                return {
                    civInfo.addStat(Stat.Faith, gainedFaith)

                    if (notification != null) {
                        val notificationText =
                            if (notification.hasPlaceholderParameters())
                                notification.fillPlaceholders(gainedFaith.tr())
                            else notification
                        civInfo.addNotification(notificationText, LocationAction(tile?.position), NotificationCategory.Religion, NotificationIcon.Faith)
                    }
                    true
                }
            }

            UniqueType.OneTimeGainTechPercent -> {
                val tech = unique.params[1]
                val amount = unique.params[0].toFloatOrNull()
                if (amount == null || tech !in civInfo.gameInfo.ruleset.technologies || civInfo.tech.isResearched(tech)) return null
                val scienceGain = (civInfo.tech.costOfTech(tech) * amount / 100).roundToInt()
                if (scienceGain == 0) return null

                return {
                    if (civInfo.tech.techsInProgress[tech] == null) {
                        civInfo.tech.techsInProgress[tech] = scienceGain
                    }
                    else civInfo.tech.techsInProgress[tech] = civInfo.tech.techsInProgress[tech]!! + scienceGain

                    val filledNotification = if (notification != null && notification.hasPlaceholderParameters())
                        notification.fillPlaceholders(scienceGain.tr())
                    else notification

                    val notificationText = getNotificationText(
                        filledNotification, triggerNotificationText,
                        "You have gained [$scienceGain] Science towards researching [$tech]"
                    )

                    civInfo.addNotification(notificationText!!, LocationAction(tile?.position), NotificationCategory.General, NotificationIcon.Science)

                    true
                }
            }

            UniqueType.OneTimeFreeBelief -> {
                if (!civInfo.isMajorCiv) return null
                val beliefType = BeliefType.valueOf(unique.params[0])
                val religionManager = civInfo.religionManager
                if ((beliefType != BeliefType.Pantheon && beliefType != BeliefType.Any)
                        && religionManager.religionState <= ReligionState.Pantheon)
                    return null // situation where we're trying to add a formal religion belief to a civ that hasn't founded a religion
                if (religionManager.numberOfBeliefsAvailable(beliefType) == 0)
                    return null // no more available beliefs of this type

                return {
                    var religionIcon = beliefType.name
                    if (beliefType == BeliefType.Any && religionManager.religionState <= ReligionState.Pantheon) {
                        religionManager.freeBeliefs.add(BeliefType.Pantheon.name, 1) // add pantheon instead of any type
                        religionIcon = BeliefType.Pantheon.name
                    }
                    else
                        religionManager.freeBeliefs.add(beliefType.name, 1)

                    if (notification != null) {
                        civInfo.addNotification(
                            notification,
                            NotificationCategory.Religion,
                            NotificationIcon.Faith,
                            "ReligionIcons/${religionIcon}"
                        )
                    }
                    true
                }
            }

            UniqueType.OneTimeRevealEntireMap -> {
                return {
                    if (notification != null) {
                        civInfo.addNotification(notification, LocationAction(tile?.position), NotificationCategory.General, NotificationIcon.Scout)
                    }
                    val tiles = civInfo.gameInfo.tileMap.values
                    tiles.forEach { it.setExplored(civInfo, true) }
                    if (!civInfo.isBarbarian)
                        civInfo.cache.discoverNaturalWonders(tiles)
                    true
                }
            }
            UniqueType.OneTimeRevealSpecificMapTiles -> {
                if (tile == null) return null

                // "Reveal up to [amount/'all'] [tileFilter] within a [amount] tile radius"
                val amount = unique.params[0]
                val filter = unique.params[1]
                val radius = resolveNonNegativeAmount(unique.params[2], gameContext) ?: return null

                val isAll = amount in Constants.all
                val positions = ArrayList<HexCoord>()

                var explorableTiles = tile.getTilesInDistance(radius)
                    .filter { !it.isExplored(civInfo) && it.matchesFilter(filter, civInfo) }

                if (explorableTiles.none())
                    return null

                if (!isAll)
                    explorableTiles = explorableTiles.shuffled(tileBasedRandom).take(amount.toInt())

                return {
                    for (explorableTile in explorableTiles) {
                        explorableTile.setExplored(civInfo, true)
                        civInfo.setLastSeenImprovement(explorableTile.position, explorableTile.improvement)
                        positions += explorableTile.position
                    }

                    if (notification != null) {
                        civInfo.addNotification(
                            notification,
                            LocationAction(positions.asSequence()),
                            NotificationCategory.War,
                            if (unique.params[1] == Constants.barbarianEncampment)
                                NotificationIcon.Barbarians else NotificationIcon.Scout
                        )
                    }
                    true
                }
            }

            UniqueType.OneTimeHideSpecificMapTiles -> {
                if (tile == null) return null

                // "Hide up to [amount/'all'] [tileFilter] within a [amount] tile radius"
                val amount = unique.params[0]
                val filter = unique.params[1]
                val radius = resolveNonNegativeAmount(unique.params[2], gameContext) ?: return null

                val isAll = amount in Constants.all
                val positions = ArrayList<HexCoord>()

                var hideableTiles = tile.getTilesInDistance(radius)
                    .filter { it.isExplored(civInfo) && it.matchesFilter(filter) }

                if (hideableTiles.none())
                    return null

                if (!isAll)
                    hideableTiles = hideableTiles.shuffled(tileBasedRandom).take(amount.toInt())

                return {
                    for (hideableTile in hideableTiles) {
                        hideableTile.setExplored(civInfo, false)
                        // Tiles in the sight range of our units or cities become visible again on the next cache update
                        civInfo.viewableTiles = civInfo.viewableTiles - hideableTile
                        positions += hideableTile.position
                    }

                    if (notification != null) {
                        civInfo.addNotification(
                            notification,
                            LocationAction(positions.asSequence()),
                            NotificationCategory.War,
                            NotificationIcon.Scout
                        )
                    }
                    true
                }
            }

            UniqueType.OneTimeRevealCrudeMap -> {
                if (tile == null) return null

                // "From a randomly chosen tile [amount] tiles away from the ruins,
                // reveal tiles up to [amount] tiles away with [amount]% chance"
                val distance = resolveNonNegativeAmount(unique.params[0], gameContext) ?: return null
                val radius = resolveNonNegativeAmount(unique.params[1], gameContext) ?: return null
                val chance = unique.params[2].toFloat() / 100f

                val revealCenter = tile.getTilesAtDistance(distance)
                    .filter { !it.isExplored(civInfo) }
                    .toList()
                    .randomOrNull(tileBasedRandom)
                    ?: return null

                return {
                    revealCenter.forEachTileInDistance(radius, { tileBasedRandom.nextFloat() < chance }) {
                        it.setExplored(civInfo, true)
                    }
                    civInfo.cache.updateViewableTiles()
                    if (notification != null)
                        civInfo.addNotification(
                            notification,
                            tile.position,
                            NotificationCategory.General,
                            NotificationIcon.Ruins
                        )
                    true
                }
            }

            UniqueType.OneTimeTriggerVoting -> {
                return {
                    for (civ in civInfo.gameInfo.civilizations)
                        if (!civ.isBarbarian && !civ.isSpectator)
                            civ.addFlag(
                                CivFlags.TurnsTillNextDiplomaticVote.name,
                                civInfo.getTurnsBetweenDiplomaticVotes()
                            )
                    if (notification != null)
                        civInfo.addNotification(notification, NotificationCategory.General, NotificationIcon.Diplomacy)
                    true
                }
            }

            UniqueType.OneTimeGlobalSpiesWhenEnteringEra -> {
                if (!civInfo.isMajorCiv) return null
                if (!civInfo.gameInfo.isEspionageEnabled()) return null

                return {
                    val currentEra = civInfo.getEra().name
                    for (otherCiv in civInfo.gameInfo.getAliveMajorCivs()) {
                        if (currentEra !in otherCiv.espionageManager.erasSpyEarnedFor) {
                            val spy = otherCiv.espionageManager.addSpy()
                            otherCiv.espionageManager.erasSpyEarnedFor.add(currentEra)
                            if (otherCiv == civInfo || otherCiv.knows(civInfo))
                            // We don't tell which civilization entered the new era, as that is done in the notification directly above this one
                                spy.addNotification("We have recruited [${spy.name}] as a spy!")
                            else
                                spy.addNotification("After [an unknown civilization] entered the [$currentEra], we have recruited [${spy.name}] as a spy!")
                        }
                    }
                    true
                }
            }

            UniqueType.OneTimeSpiesLevelUp -> {
                if (!civInfo.isMajorCiv) return null
                if (!civInfo.gameInfo.isEspionageEnabled()) return null

                return {
                    civInfo.espionageManager.spyList.forEach { it.levelUpSpy(resolveAmount(unique.params[0], civInfo, city) ?: 0) }
                    true
                }
            }

            UniqueType.OneTimeGainSpy -> {
                if (!civInfo.isMajorCiv) return null
                if (!civInfo.gameInfo.isEspionageEnabled()) return null

                return {
                    val spy = civInfo.espionageManager.addSpy()
                    spy.addNotification("We have recruited [${spy.name}] as a spy!")
                    true
                }
            }

            UniqueType.OneTimeLoseSpy -> {
                if (!civInfo.isMajorCiv) return null
                if (!civInfo.gameInfo.isEspionageEnabled()) return null
                if (civInfo.espionageManager.spyList.isEmpty()) return null

                return {
                    civInfo.espionageManager.removeSpy()
                    true
                }
            }

            UniqueType.OneTimeTakeOverTilesInCity -> {
                val applicableCities = getApplicableCities(unique.params[1])
                if (applicableCities.none()) return null
                if (applicableCities.none { it.expansion.chooseNewTileToOwn() != null }) return null

                return {
                    val positiveAmount = resolveAmount(unique.params[0], civInfo, city) ?: 0
                    for (applicableCity in applicableCities) {
                        var tilesToTake = positiveAmount
                        while (tilesToTake > 0) {
                            val tileToOwn = applicableCity.expansion.chooseNewTileToOwn() ?: break
                            applicableCity.expansion.takeOwnership(tileToOwn)
                            tilesToTake--
                        }
                    }
                    if (notification != null)
                        civInfo.addNotification(notification, LocationAction(applicableCities.map { it.location.toHexCoord() }), NotificationCategory.Cities, NotificationIcon.City)
                    true
                }
            }

            UniqueType.OneTimeLoseTilesInCity -> {
                val applicableCities = getApplicableCities(unique.params[1])
                if (applicableCities.none()) return null
                if (applicableCities.none { city -> city.getTiles().any { tile -> !tile.isCityCenter() } })
                    return null

                return {
                    val positiveAmount = resolveAmount(unique.params[0], civInfo, city) ?: 0
                    for (applicableCity in applicableCities) {
                        var tilesToLose = positiveAmount
                        // Tiles are lost in reverse order of acquisition - the most recently acquired go first
                        for (tileToLose in applicableCity.getTiles().toList().asReversed()) {
                            if (tilesToLose <= 0) break
                            if (tileToLose.isCityCenter()) continue
                            applicableCity.expansion.relinquishOwnership(tileToLose)
                            tilesToLose--
                        }
                    }
                    if (notification != null)
                        civInfo.addNotification(notification, LocationAction(applicableCities.map { it.location.toHexCoord() }), NotificationCategory.Cities, NotificationIcon.City)
                    true
                }
            }

            UniqueType.GainFreeBuildings -> {
                val freeBuilding = civInfo.getEquivalentBuilding(unique.params[0])
                val applicableCities = getApplicableCities(unique.params[1])
                if (applicableCities.none()) return null

                return {
                    for (applicableCity in applicableCities) {
                        applicableCity.cityConstructions.freeBuildingsProvidedFromThisCity.addToMapOfSets(applicableCity.id, freeBuilding.name)

                        if (applicableCity.cityConstructions.containsBuildingOrEquivalent(freeBuilding.name)) continue
                        applicableCity.cityConstructions.completeConstruction(freeBuilding)
                    }
                    true
                }
            }
            UniqueType.FreeStatBuildings -> {
                val stat = Stat.safeValueOf(unique.params[0]) ?: return null
                return {
                    civInfo.civConstructions.addFreeStatBuildings(stat,
                        resolveAmount(unique.params[1], civInfo, city) ?: 0)
                    true
                }
            }
            UniqueType.FreeSpecificBuildings ->{
                val building = ruleset.buildings[unique.params[0]] ?: return null
                return {
                    civInfo.civConstructions.addFreeBuildings(building,
                        resolveAmount(unique.params[1], civInfo, city) ?: 0)
                    true
                }
            }

            UniqueType.RemoveBuilding -> {
                val applicableCities = getApplicableCities(unique.params[1])
                if (applicableCities.none()) return null

                return {
                    for (applicableCity in applicableCities) {
                        val buildingsToRemove = applicableCity.cityConstructions.getBuiltBuildings().filter {
                            it.matchesFilter(unique.params[0], applicableCity.state)
                        }
                        for (building in buildingsToRemove) applicableCity.cityConstructions.removeBuilding(building)
                    }
                    if (notification != null)
                        civInfo.addNotification(
                            notification,
                            LocationAction(applicableCities.map { it.location.toHexCoord() }),
                            NotificationCategory.Cities,
                            NotificationIcon.Construction
                        )
                    true
                }
            }

            UniqueType.OneTimeSellBuilding -> {
                val applicableCities = getApplicableCities(unique.params[1])
                if (applicableCities.none()) return null

                return {
                    for (applicableCity in applicableCities) {
                        val buildingsToSell = applicableCity.cityConstructions.getBuiltBuildings().filter {
                            it.matchesFilter(unique.params[0], applicableCity.state) && it.isSellable()
                        }

                        for (building in buildingsToSell) applicableCity.sellBuilding(building)
                    }
                    if (notification != null)
                        civInfo.addNotification(
                            notification,
                            LocationAction(applicableCities.map { it.location.toHexCoord() }),
                            NotificationCategory.Cities,
                            NotificationIcon.Gold
                        )
                    true
                }
            }

            UniqueType.OneTimeUnitHeal -> {
                if (unit == null) return null
                if (unit.health == unit.getMaxHealth()) return null
                return {
                    unit.healBy(resolveAmount(unique.params[1], civInfo, city) ?: 0)
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name, "Heal Instantly")
                    true
                }
            }
            UniqueType.OneTimeUnitDamage -> {
                if (unit == null) return null
                return {
                    unit.takeDamage(resolveAmount(unique.params[1], civInfo, city) ?: 0)
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name)
                    true
                }
            }
            UniqueType.OneTimeUnitGainXP -> {
                if (unit == null) return null
                return {
                    unit.promotions.XP += resolveAmount(unique.params[1], civInfo, city) ?: 0
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name, "UnitActionIcons/Promote")
                    true
                }
            }
            UniqueType.OneTimeUnitGainMovement, UniqueType.OneTimeUnitLoseMovement -> {
                if (unit == null) return null
                return {
                    val movementToUse =
                        if (unique.type == UniqueType.OneTimeUnitLoseMovement)
                            unique.params[1].toFloat()
                        else -unique.params[1].toFloat()
                    unit.useMovementPoints(movementToUse)
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name)
                    true
                }
            }
            UniqueType.OneTimeUnitGainStatus -> {
                if (unit == null) return null
                if (unique.params[1] !in unit.civ.gameInfo.ruleset.unitPromotions) return null
                return {
                    unit.setStatus(unique.params[1], resolveAmount(unique.params[2], civInfo, city) ?: 0)
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name, unique.params[1])
                    true
                }
            }
            UniqueType.OneTimeUnitLoseStatus -> {
                if (unit == null) return null
                if (!unit.hasStatus(unique.params[1])) return null
                return {
                    unit.removeStatus(unique.params[1])
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name, unique.params[1])
                    true
                }
            }
            UniqueType.OneTimeUnitDestroyed -> {
                if (unit == null) return null
                return {
                    if (notification != null)
                        unit.civ.addNotification(notification, LocationAction(unit.getTile().position), NotificationCategory.Units, unit.name, "OtherIcons/DisbandUnit")
                    unit.destroy()
                    true
                }
            }
            UniqueType.OneTimeUnitUpgrade, UniqueType.OneTimeUnitSpecialUpgrade -> {
                if (unit == null) return null
                val upgrade = unit.upgrade.getUpgradesOfKind(isSpecial = unique.type == UniqueType.OneTimeUnitSpecialUpgrade)
                    .filter { unit.upgrade.canPerformUpgrade(it, isFree = true) }
                    .minByOrNull { it.upgradedUnit.cost }
                    ?: return null
                return {
                    unit.upgrade.performUpgrade(upgrade, isFree = true)
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name, "UnitActionIcons/Upgrade")
                    true
                }
            }
            UniqueType.OneTimeUnitGainPromotion -> {
                if (unit == null) return null
                val promotion = unit.civ.gameInfo.ruleset.unitPromotions.keys
                    .firstOrNull { it == unique.params[1] }
                    ?: return null
                return {
                    unit.promotions.addPromotion(promotion, true)
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name, promotion)
                    true
                }
            }
            UniqueType.OneTimeUnitRemovePromotion -> {
                if (unit == null) return null
                val promotion = unit.civ.gameInfo.ruleset.unitPromotions.keys
                    .firstOrNull { it == unique.params[1]}
                    ?: return null
                return {
                    unit.promotions.removePromotion(promotion)
                    if (notification != null)
                        unit.civ.addNotification(notification, MapUnitAction(unit), NotificationCategory.Units, unit.name, promotion)
                    true
                }
            }

            UniqueType.OneTimeRemoveResourcesFromTile -> {
                if (tile == null) return null
                val resource = tile.tileResource ?: return null
                val resourceFilter = unique.params[0]
                if (!resource.matchesFilter(resourceFilter)) return null
                return {
                    tile.tileResource = null
                    tile.resourceAmount = 0
                    true
                }
            }

            UniqueType.OneTimeRemoveImprovementsFromTile -> {
                if (tile == null) return null
                val tileImprovement = tile.tileImprovement ?: return null
                val improvementFilter = unique.params[0]
                if (!tileImprovement.matchesFilter(improvementFilter)) return null
                return {
                    // Don't remove the improvement if we're just removing the roads
                    if (improvementFilter != Constants.allRoad) {
                        tile.removeImprovement()
                    }

                    // Remove the roads if desired
                    if (improvementFilter == "All" || improvementFilter == Constants.allRoad) {
                        tile.removeRoad()
                    }
                    true
                }
            }

            UniqueType.OneTimeChangeTerrain -> {
                if (tile == null) return null
                val terrain = ruleset.terrains[unique.params[0]] ?: return null
                if (terrain.name == Constants.river)
                    return getOneTimeChangeRiverTriggerFunction(tile)
                if (terrain.type.isBaseTerrain && tile.baseTerrain == terrain.name) return null
                if (tile.isCityCenter() && terrain.type != TerrainType.Land) return null
                if (tile.terrainFeatures.contains(terrain.name)) return null
                if (terrain.type == TerrainType.TerrainFeature && !terrain.occursOn.contains(tile.lastTerrain.name))
                    return null

                return {
                    when (terrain.type) {
                        TerrainType.Land, TerrainType.Water -> tile.setBaseTerrain(terrain)
                        TerrainType.TerrainFeature -> tile.addTerrainFeature(terrain.name)
                        TerrainType.NaturalWonder -> NaturalWonderGenerator.placeNaturalWonder(terrain, tile)
                    }
                    TileNormalizer.normalizeToRuleset(tile, ruleset)
                    tile.getUnits().filter { !it.movement.canPassThrough(tile) }.toList()
                        .forEach { it.movement.teleportToClosestMoveableTile() }
                    true
                }
            }
            UniqueType.OneTimeAddResource -> {
                if (tile == null) return null
                val resourceName = unique.params[0]
                val resource = ruleset.tileResources[resourceName] ?: return null
                if (resource.terrainsCanBeFoundOn.none { it == tile.baseTerrain || tile.terrainFeatures.contains(it) }) return null
                return {
                    // Remove the original resources
                    if (tile.tileResource != null) {
                        tile.tileResource = null
                        tile.resourceAmount = 0
                    }
                    
                    // Same deal as the place resource command
                    tile.setTileResource(resource, majorDeposit = false)
                    tile.getOwner()?.cache?.updateCivResources()
                    TileNormalizer.normalizeToRuleset(tile, ruleset)
                    true
                }
            }
            
            UniqueType.OneTimeTakeOverTilesInRadius -> {
                if (tile == null) return null
                if (civInfo.cities.isEmpty()) return null
                val tileFilter = unique.params[0]
                val radius = resolveNonNegativeAmount(unique.params[1], gameContext) ?: return null
                val tilesToTakeOver = tile.getTilesInDistance(radius)
                    .filter {
                        !it.isCityCenter() && it.matchesFilter(tileFilter) && it.getOwner() != civInfo
                    }.toList()
                if (tilesToTakeOver.none()) return null

                /** Lower is better */
                @Readonly fun cityPriority(city: City) = city.getCenterTile().aerialDistanceTo(tile) + (if (city.isBeingRazed) 5 else 0)

                val citiesWithAdjacentTiles = tilesToTakeOver.asSequence()
                    .flatMap { it.neighbors + it }
                    .map { it.owningCity }
                    .filterNotNull()
                    .filter { it.civ == civInfo }
                    .toSet()

                val cityToAddTo = citiesWithAdjacentTiles.minByOrNull { cityPriority(it) }
                    ?: civInfo.cities.minBy { cityPriority(it) }

                return {
                    val civsToNotify = mutableSetOf<Civilization>()
                    for (tileToTakeOver in tilesToTakeOver) {
                        val otherCiv = tileToTakeOver.getOwner()
                        if (otherCiv != null) {
                            // decrease relations for -10 pt/tile
                            otherCiv.getDiplomacyManagerOrMeet(civInfo).addModifier(DiplomaticModifiers.StealingTerritory, -10f)
                            civsToNotify.add(otherCiv)
                        }
                        // check if civ has stolen a tile from a citystate
                        if (otherCiv != null && otherCiv.isCityState) {
                            // create this varibale diplomacyCityState for more readability
                            val diplomacyCityState = otherCiv.getDiplomacyManagerOrMeet(civInfo)
                            diplomacyCityState.addInfluence(-15f)

                            if (!diplomacyCityState.hasFlag(DiplomacyFlags.TilesStolen)) {
                                civInfo.popupAlerts.add(PopupAlert(AlertType.TilesStolen, otherCiv.civID))
                                diplomacyCityState.setFlag(DiplomacyFlags.TilesStolen, 1)
                            }
                        }
                        cityToAddTo.expansion.takeOwnership(tileToTakeOver)
                    }

                    for (otherCiv in civsToNotify)
                        otherCiv.addNotification("Your territory has been stolen by [$civInfo]!",
                            tile.position, NotificationCategory.Cities, civInfo.civName, NotificationIcon.War)

                    true
                }
            }
            
            UniqueType.OneTimeUnitTakeOverCityState -> {
                val canHostileTakeover = unit != null
                    && unit.currentTile.owningCity?.civ?.isCityState == true
                    && unit.currentTile.owningCity?.civ != unit.civ
                    && unit.currentTile.owningCity?.civ?.isAtWarWith(unit.civ) == false
                
                if (!canHostileTakeover) return null
                return {
                    val takeOverVictim = unit.currentTile.owningCity!!.civ
                    takeOverVictim.cityStateFunctions.hostileTakeover(unit.civ)
                    true
                }
            }

            UniqueType.OneTimeLoseTilesInRadius -> {
                if (tile == null) return null
                if (civInfo.cities.isEmpty()) return null
                val tileFilter = unique.params[0]
                val radius = resolveNonNegativeAmount(unique.params[1], gameContext) ?: return null
                val tilesToLose = tile.getTilesInDistance(radius)
                    .filter {
                        val owningCity = it.getCity()
                        // City centers can never be lost - they are inherent to the city
                        !it.isCityCenter() && owningCity != null && owningCity.civ == civInfo
                            && it.matchesFilter(tileFilter)
                    }.toList()
                if (tilesToLose.none()) return null

                return {
                    for (tileToLose in tilesToLose)
                        tileToLose.getCity()!!.expansion.relinquishOwnership(tileToLose)
                    true
                }
            }

            UniqueType.OneTimeUnitGetsName -> {
                if (unit == null) return null
                val unitNameGroup = unique.params[1]
                // Get both the name and associated unique for the unit name
                val pair = ruleset.unitNameGroups.values.filter {
                        // Get all unit name groups that match the name or a tag
                        it.name == unitNameGroup || it.hasTagUnique(unitNameGroup, unit.cache.state)
                    }
                    .filter {
                        // Validate that it's available
                        it.getMatchingUniques(UniqueType.OnlyAvailable, GameContext.IgnoreConditionals)
                            .none { unique -> !unique.conditionalsApply(unit.cache.state) } &&
                        it.getMatchingUniques(UniqueType.Unavailable, GameContext.IgnoreConditionals)
                            .none { unique -> unique.conditionalsApply(unit.cache.state) }
                    }
                    .flatMap { group -> 
                        // Grab only names that haven't been taken
                        group.unitNames.filter {
                            name -> name !in civInfo.gameInfo.unitNamesTaken
                        }
                        // Make a pair of the name and the group instance
                        .map { it to group }
                    }
                    .shuffled(rng).firstOrNull()
                if (pair == null) return null

                return {
                    unit.instanceName = pair.first
                    civInfo.gameInfo.unitNamesTaken.add(pair.first)
                    unit.promotions.addPromotion(pair.first, true)
                    for (groupUnique in pair.second.uniqueObjects) {
                        if (groupUnique.isTriggerable && !groupUnique.hasTriggerConditional() && groupUnique.conditionalsApply(unit.cache.state)) {
                            triggerUnique(groupUnique, unit)
                        }
                    }
                    true
                }
            }

            UniqueType.OneTimeGlobalAlert -> {
                if (triggerNotificationText == null) return null
                val alertText = unique.params[0]
                return {
                    UniqueTriggerExecutors.triggerGlobalAlerts(civInfo, alertText, triggerNotificationText)
                }
            }

            else -> return null
        }
    }

    @Readonly
    private fun getNotificationText(notification: String?, triggerNotificationText: String?, effectNotificationText: String): String? {
        return if (!notification.isNullOrEmpty()) notification
        else if (triggerNotificationText != null)
        {
            if (UncivGame.Current.translations.triggerNotificationEffectBeforeCause(UncivGame.Current.settings.language))
                "{$effectNotificationText}{ }{$triggerNotificationText}"
            else "{$triggerNotificationText}{ }{$effectNotificationText}"
        }
        else null
    }

    private fun getOneTimeChangeRiverTriggerFunction(tile: Tile): (()->Boolean)? {
        if (tile.neighbors.none { it.isLand && !tile.isConnectedByRiver(it) })
            return null  // no place for another river
        return { RiverGenerator.continueRiverOn(tile) }
    }
}
