package com.unciv.logic.multiplayer

import com.badlogic.gdx.files.FileHandle
import com.unciv.logic.civilization.diplomacy.DiplomacyManager
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.view.GameView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import com.unciv.UncivGame
import com.unciv.logic.UncivShowableException
import com.unciv.logic.trade.Trade
import com.unciv.logic.trade.TradeOffer
import com.unciv.logic.trade.TradeOfferType
import com.unciv.logic.trade.TradeRequest
import com.unciv.logic.map.MapParameters
import com.unciv.models.metadata.GameParameters
import com.unciv.models.metadata.GameSetupInfo
import com.unciv.models.UnitActionType
import com.unciv.models.ruleset.unique.UniqueType
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(BaseTestRunner::class)
class AuthoritativeTurnClientTest {
    @Test
    fun authoritativeRoomsRequireOnlineSimultaneousMode() {
        val fixture = TestGame()
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        assertThrows(UncivShowableException::class.java) {
            runBlocking { UncivGame.Current.loadGame(fixture.gameInfo) }
        }
        assertEquals(null, UncivGame.Current.worldScreen)
    }

    @Test
    fun playerViewsSubmitRenameAndMovementWithoutMutatingTheConfirmedUnit() {
        val fixture = TestGame().apply { makeHexagonalMap(3) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val unit = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val view = GameView(fixture.gameInfo, civ).getMapUnitView(unit)
        assertTrue(view.trySetInstanceName("Vanguard"))
        assertTrue(view.tryMoveToTile(GameView(fixture.gameInfo, civ).getTile(fixture.getTile(1, 0))))
        assertTrue(view.tryDisband())
        assertEquals("unit.disband", received.last().type)
        assertEquals(listOf("unit.rename", "unit.move", "unit.disband"), received.map { it.type })
        assertEquals(null, unit.instanceName)
        assertEquals(fixture.getTile(0, 0), unit.currentTile)
        assertFalse(view.tryAddPromotion("Drill I"))
        assertFalse(view.trySetMoveToAction(GameView(fixture.gameInfo, civ).getTile(fixture.getTile(1, 0))))
        assertFalse(unit.isDestroyed)
    }

    @Test
    fun unitManagementActionsSubmitIntentsWithoutMutatingTheConfirmedState() {
        val fixture = TestGame().apply { makeHexagonalMap(3) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val unit = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        val worker = fixture.addUnit("Worker", civ, fixture.getTile(1, 0))
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val gameView = GameView(fixture.gameInfo, civ)
        val unitView = gameView.getMapUnitView(unit)
        val workerView = gameView.getMapUnitView(worker)
        val target = gameView.getTile(fixture.getTile(1, 0))
        val targetBaseUnit = fixture.ruleset.units.getValue("Warrior")

        assertTrue(unitView.tryUpgradeTo(targetBaseUnit))
        assertEquals("unit.upgrade", received.last().type)
        assertEquals("Warrior", received.last().name)
        assertFalse(received.last().flag)
        assertTrue(unitView.tryUpgradeAllTo(targetBaseUnit))
        assertTrue(received.last().flag)
        assertTrue(unitView.tryAddPromotions(listOf("Drill I")))
        assertEquals("unit.promote", received.last().type)
        assertEquals(listOf("Drill I"), received.last().names)
        assertTrue(workerView.tryStartWorkingOnImprovement(fixture.ruleset.tileImprovements.getValue("Farm")))
        assertEquals("unit.improvement", received.last().type)
        assertTrue(workerView.tryStopWorkingOnImprovement())
        assertEquals("unit.stopImprovement", received.last().type)
        assertTrue(workerView.tryStartRoadConnection(target))
        assertEquals("unit.road", received.last().type)
        assertTrue(unitView.trySwapMoveToTile(target, keepEscorting = true))
        assertEquals("unit.swap", received.last().type)
        assertTrue(received.last().flag)
        assertTrue(unitView.tryResetAction())
        assertEquals("unit.resetAction", received.last().type)
        assertTrue(unitView.tryDisband())
        assertEquals("unit.disband", received.last().type)

        assertEquals("Warrior", unit.name)
        assertTrue(unit.promotions.promotions.isEmpty())
        assertTrue(unit.currentTile.improvementInProgress == null)
        assertTrue(worker.automatedRoadConnectionDestination == null)
        assertEquals(fixture.getTile(0, 0), unit.currentTile)
        assertEquals(1, civ.cities.size)
        assertEquals(city.id, civ.cities.single().id)
        assertFalse(unit.isDestroyed)
        assertFalse(worker.isDestroyed)
    }

    @Test
    fun cityPurchasesAreQueuedWithoutSpendingTheClientsFunds() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        civ.addGold(1000)
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val cityView = GameView(fixture.gameInfo, civ).getCityView(city)
        assertTrue(cityView.constructions.purchaseConstruction(fixture.ruleset.units.getValue("Warrior"), -1, com.unciv.models.stats.Stat.Gold, null))
        assertEquals("city.purchase", received.single().type)
        assertEquals(city.id, received.single().cityId)
        assertEquals(1000, civ.gold)
        assertEquals(0, civ.units.getCivUnits().count())
        assertTrue(cityView.trySetRazing(true))
        assertEquals("city.raze", received.last().type)
        assertTrue(received.last().flag)
        assertFalse(city.isBeingRazed)
    }

    @Test
    fun cityProductionResearchAndPolicyChoicesOnlyQueueIntents() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val view = GameView(fixture.gameInfo, civ)
        val queue = city.cityConstructions.constructionQueue.toList()
        assertTrue(view.getCityView(city).tryAddToQueue("Warrior"))
        assertTrue(view.civView.tryChooseResearch(listOf("Pottery")))
        assertTrue(view.civView.tryAdoptPolicy("Tradition"))
        assertEquals(listOf("city.queue", "tech.choose", "policy.adopt"), received.map { it.type })
        assertEquals(queue, city.cityConstructions.constructionQueue)
        assertTrue(civ.tech.techsToResearch.isEmpty())
        assertFalse(civ.policies.isAdopted("Tradition"))
    }

    @Test
    fun cityManagementActionsSubmitIntentsWithoutMutatingTheConfirmedState() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        civ.addGold(1000)
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val gameView = GameView(fixture.gameInfo, civ)
        val cityView = gameView.getCityView(city)
        val tile = gameView.getTile(fixture.getTile(1, 0))
        val tile2 = gameView.getTile(fixture.getTile(0, 1))
        val warrior = fixture.ruleset.units.getValue("Warrior")
        val building = fixture.ruleset.buildings.getValue("Monument")
        val workedBefore = city.workedTiles.toSet()

        assertTrue(cityView.tryRenameCity("Nova"))
        assertEquals("city.rename", received.last().type)
        assertTrue(cityView.tryBuyTile(tile))
        assertEquals("city.buyTile", received.last().type)
        assertTrue(cityView.tryBuyTiles(listOf(tile, tile2)))
        assertEquals("city.buyTiles", received.last().type)
        assertEquals(2, received.last().names.size)
        assertTrue(cityView.tryWorkTile(tile, lockTile = true))
        assertEquals("city.workTile", received.last().type)
        assertTrue(received.last().flag)
        assertTrue(cityView.tryStopWorkingTile(tile))
        assertEquals("city.stopWorkingTile", received.last().type)
        assertTrue(cityView.tryLockTile(tile))
        assertEquals("city.lockTile", received.last().type)
        assertTrue(cityView.tryUnlockTile(tile))
        assertEquals("city.unlockTile", received.last().type)
        cityView.toggleAutoLockTiles()
        assertEquals("city.toggleAutoLock", received.last().type)
        cityView.tryClaimTile(fixture.getTile(1, 0))
        assertEquals("city.claimTile", received.last().type)
        assertTrue(cityView.trySetCityFocus(com.unciv.logic.city.CityFocus.GoldFocus))
        assertEquals("city.focus", received.last().type)
        assertTrue(cityView.tryToggleAvoidGrowth())
        assertEquals("city.avoidGrowth", received.last().type)
        assertTrue(cityView.tryEnableManualSpecialists())
        assertEquals("city.manualSpecialists", received.last().type)
        assertTrue(cityView.tryDisableManualSpecialists())
        assertTrue(cityView.tryAssignSpecialist("Artist"))
        assertEquals("city.specialist", received.last().type)
        assertEquals(1, received.last().index)
        assertTrue(cityView.tryUnassignSpecialist("Artist"))
        assertEquals(-1, received.last().index)
        assertTrue(cityView.tryReassignPopulation(resetLocked = true))
        assertEquals("city.reassignPopulation", received.last().type)
        assertTrue(received.last().flag)
        assertTrue(cityView.tryAnnexCity())
        assertEquals("city.annex", received.last().type)
        assertTrue(cityView.trySetRazing(true))
        assertEquals("city.raze", received.last().type)
        assertTrue(cityView.trySellBuilding(building))
        assertEquals("city.sellBuilding", received.last().type)
        assertTrue(cityView.tryAddToQueueWithTile(building, tile))
        assertEquals("city.queueTile", received.last().type)
        assertTrue(cityView.tryAddToQueueConstruction(warrior, addToTop = true))
        assertEquals("city.queue", received.last().type)
        assertTrue(received.last().flag)
        assertTrue(cityView.tryRemoveFromQueue(0, false))
        assertEquals("city.queueRemove", received.last().type)
        assertEquals(0, cityView.tryRaisePriority(1))
        assertEquals("city.queueRaise", received.last().type)
        assertTrue(cityView.tryLowerPriority(0) != null)
        assertEquals("city.queueLower", received.last().type)
        assertTrue(cityView.tryMoveEntryToTop(1))
        assertEquals("city.queueTop", received.last().type)
        assertTrue(cityView.tryMoveEntryToEnd(0))
        assertEquals("city.queueEnd", received.last().type)
        assertTrue(cityView.tryRemoveAllByName("Warrior"))
        assertEquals("city.removeQueueAll", received.last().type)
        assertTrue(cityView.tryDisableConstruction("Warrior"))
        assertEquals("city.disableConstruction", received.last().type)
        assertTrue(cityView.tryEnableConstruction("Warrior"))
        assertEquals("city.enableConstruction", received.last().type)
        assertTrue(cityView.constructions.purchaseConstruction(
            warrior, -1, com.unciv.models.stats.Stat.Gold, tile
        ))
        assertEquals("city.purchase", received.last().type)
        assertTrue(received.last().flag)
        assertTrue(cityView.constructions.purchaseConstruction(warrior, -1, "Mana", tile))
        assertEquals("city.purchaseVariable", received.last().type)
        assertEquals(listOf("Mana"), received.last().names)
        assertTrue(received.last().flag)
        assertTrue(cityView.viewingCiv().tryDisableCivConstruction("Warrior"))
        assertEquals("civ.disableConstruction", received.last().type)
        assertTrue(cityView.viewingCiv().tryEnableCivConstruction("Warrior"))
        assertEquals("civ.enableConstruction", received.last().type)
        assertTrue(cityView.viewingCiv().tryAddConstructionToAllCities("Warrior"))
        assertEquals("civ.addConstructionAll", received.last().type)
        assertTrue(cityView.viewingCiv().tryAddConstructionToTopInAllCities("Warrior"))
        assertEquals("civ.addConstructionTopAll", received.last().type)
        assertTrue(cityView.viewingCiv().tryRemoveConstructionFromAllCities("Warrior"))
        assertEquals("civ.removeConstructionAll", received.last().type)

        assertEquals(city.name, cityView.name)
        assertEquals(1000, civ.gold)
        assertTrue(city.cityConstructions.constructionQueue.none { it == "Warrior" })
        assertEquals(workedBefore, city.workedTiles)
        assertEquals(com.unciv.logic.city.CityFocus.NoFocus, city.getCityFocus())
        assertFalse(city.avoidGrowth)
        assertFalse(city.manualSpecialists)
        assertTrue(city.population.specialistAllocations.isEmpty())
        assertFalse(city.isBeingRazed)
        assertFalse(city.isPuppet)
    }

    @Test
    fun spyMovementIsSubmittedWithoutMutatingTheConfirmedState() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val spy = civ.espionageManager.addSpy()
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val view = GameView(fixture.gameInfo, civ)
        val spyView = view.getSpyView(spy)
        val cityView = view.getForeignCityView(city)
        assertTrue(spyView.tryMoveTo(cityView))
        assertEquals("spy.move", received.last().type)
        assertEquals(spy.name, received.last().name)
        assertEquals(city.id, received.last().cityId)
        assertTrue(spy.isIdle())
        assertEquals(null, spy.getCityOrNull())
        assertTrue(spyView.tryMoveTo(null))
        assertEquals("", received.last().cityId)
        assertTrue(spy.isIdle())
    }

    @Test
    fun combatAutomationSliderAndDefaultPromotionIntentsOnlyQueueRequests() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val bomber = fixture.addUnit("Bomber", civ, fixture.getTile(0, 0))
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val gameView = GameView(fixture.gameInfo, civ)
        val unitView = gameView.getMapUnitView(bomber)
        val target = gameView.getTile(fixture.getTile(1, 0))
        assertTrue(unitView.tryNuke(target))
        assertEquals("unit.nuke", received.last().type)
        assertTrue(unitView.tryAirSweep(target))
        assertEquals("unit.airSweep", received.last().type)
        assertTrue(unitView.tryAddPromotions(listOf("Accuracy I"), saveAsDefault = true))
        assertEquals("unit.promote", received.last().type)
        assertTrue(received.last().flag)
        assertTrue(gameView.civView.trySetGoldPercentConvertedToScience(0.5f))
        assertEquals("civ.goldToScience", received.last().type)
        assertEquals(50, received.last().index)
        assertEquals(0.6f, civ.tech.goldPercentConvertedToScience)
        assertEquals(0, bomber.attacksThisTurn)
        assertFalse(bomber.isDestroyed)
        assertFalse(bomber.promotions.promotions.contains("Accuracy I"))
        assertTrue(city.unitShouldUseSavedPromotion.isEmpty())
    }

    @Test
    fun tradeOffersAreSubmittedWithoutMutatingConfirmedState() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val rome = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val egypt = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        rome.diplomacy[egypt.civID] = DiplomacyManager(rome, egypt.civID).apply { diplomaticStatus = com.unciv.logic.civilization.diplomacy.DiplomaticStatus.Peace }
        egypt.diplomacy[rome.civID] = DiplomacyManager(egypt, rome.civID).apply { diplomaticStatus = com.unciv.logic.civilization.diplomacy.DiplomaticStatus.Peace }
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val view = GameView(fixture.gameInfo, rome)
        val tradeView = view.civView.getTradeView(view.getForeignCivView(egypt))
        tradeView.ourStagedOffers().add(TradeOffer(
            com.unciv.Constants.flatGold, TradeOfferType.Gold, 25, fixture.gameInfo.speed
        ))
        assertTrue(tradeView.tryProposeStagedTrade())
        assertEquals("trade.propose", received.last().type)
        assertEquals(egypt.civID, received.last().name)
        assertTrue(received.last().trade != null)
        assertTrue(egypt.tradeRequests.isEmpty())
        val pendingTrade = Trade().apply {
            theirOffers.add(TradeOffer(
                com.unciv.Constants.flatGold, TradeOfferType.Gold, 5, fixture.gameInfo.speed
            ))
        }
        val request = TradeRequest(rome.civID, pendingTrade)
        egypt.tradeRequests.add(request)
        assertTrue(tradeView.tryRetractOffer())
        assertEquals("trade.retract", received.last().type)
        assertEquals(egypt.civID, received.last().name)
        assertEquals(1, egypt.tradeRequests.size)
    }

    @Test
    fun publishedOutcomeCursorSurvivesReplacingTheClientSession() {
        val directory = FileHandle(File(System.getProperty("user.home"), "tmp/Unciv/authority-tests/${UUID.randomUUID()}"))
        try {
            val outbox = AuthoritativeTurnOutbox(directory)
            assertEquals(0L, outbox.lastObservedSequence())
            outbox.advanceCursor(4)
            outbox.advanceCursor(5)
            assertEquals(5L, AuthoritativeTurnOutbox(directory).lastObservedSequence())
            assertEquals(emptyList<TurnIntent>(), outbox.pending())
        } finally {
            directory.deleteDirectory()
        }
    }

    @Test
    fun queuedRequestsSurviveRestartWithTheirOriginalIdentityUntilAnOutcomeIsPublished() {
        val directory = FileHandle(File(System.getProperty("user.home"), "tmp/Unciv/authority-tests/${UUID.randomUUID()}"))
        try {
            val outbox = AuthoritativeTurnOutbox(directory)
            val first = outbox.enqueue(TurnIntent(type = "unit.rename", name = "Vanguard"))
            val second = outbox.enqueue(TurnIntent(type = "unit.move", x = 1))
            val restarted = AuthoritativeTurnOutbox(directory)
            assertEquals(listOf(first, second), restarted.pending())
            restarted.confirm(TurnIntentOutcome(requestId = first.requestId, accepted = false, reason = "Rejected"))
            assertEquals(listOf(second), AuthoritativeTurnOutbox(directory).pending())
        } finally {
            directory.deleteDirectory()
        }
    }
    @Test
    fun religionAndDiplomaticVoteViewsOnlyQueueIntents() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        fixture.addCity(civ, fixture.getTile(0, 0))
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val view = GameView(fixture.gameInfo, civ).civView
        assertTrue(view.tryChoosePantheon("God of the Sea"))
        assertEquals("religion.pantheon", received.last().type)
        assertEquals(listOf("God of the Sea"), received.last().names)
        assertTrue(view.tryFoundReligion("Solar Faith", "Buddhism", listOf("Founder", "Follower")))
        assertEquals("religion.found", received.last().type)
        assertEquals("Buddhism", received.last().name)
        assertEquals("Solar Faith", received.last().value)
        assertEquals(listOf("Founder", "Follower"), received.last().names)
        assertTrue(view.tryEnhanceReligion(listOf("Enhancer", "Follower")))
        assertEquals("religion.enhance", received.last().type)
        assertTrue(view.tryChooseFreeBeliefs(listOf("Follower")))
        assertEquals("religion.freeBeliefs", received.last().type)
        assertTrue(view.tryVoteForDiplomaticLeader(civ.civID))
        assertEquals("civ.diplomaticVote", received.last().type)
        assertTrue(view.tryVoteForDiplomaticLeader(null))
        assertEquals("", received.last().name)
        assertTrue(view.tryDismissDiplomaticVotingResults())
        assertEquals("civ.dismissDiplomaticVotingResults", received.last().type)
        assertEquals(com.unciv.logic.civilization.managers.ReligionState.None, civ.religionManager.religionState)
        assertTrue(civ.greatPeople.freeGreatPeople == 0)
        assertTrue(fixture.gameInfo.diplomaticVictoryVotesCast.isEmpty())
    }

    @Test
    fun modUnitActionsAndPromptDismissalsSubmitIntentsWithoutMutatingState() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        fixture.addCity(civ, fixture.getTile(0, 0))
        val uniqueText = "${UniqueType.OneTimeEnterGoldenAge.text} <for [1] movement>"
        val envoyType = fixture.createUnitType()
        val baseUnit = fixture.createBaseUnit(envoyType.name, uniqueText)
        baseUnit.movement = 2
        baseUnit.strength = 1
        val envoy = fixture.addUnit(baseUnit.name, civ, fixture.getTile(0, 0))
        civ.policies.shouldOpenPolicyPicker = true
        fixture.gameInfo.gameParameters.authoritativeTurnsVersion = 3
        val received = ArrayList<TurnIntent>()
        fixture.gameInfo.authoritativeIntentSink = { received.add(it) }
        val gameView = GameView(fixture.gameInfo, civ)
        val unitView = gameView.getMapUnitView(envoy)
        val triggerAction = unitView.getActions().first { it.type == UnitActionType.TriggerUnique }
        assertEquals(uniqueText, triggerAction.id)
        assertTrue(unitView.tryInvokeUnitAction(UnitActionType.TriggerUnique, triggerAction.id))
        assertEquals("unit.action", received.last().type)
        assertEquals(UnitActionType.TriggerUnique.name, received.last().name)
        assertEquals(listOf(uniqueText), received.last().names)
        assertTrue(unitView.tryInvokeTriggerUniqueAction(UniqueType.OneTimeEnterGoldenAge))
        assertEquals(listOf(uniqueText), received.last().names)
        val unique = envoy.getUniques().first { it.type == UniqueType.OneTimeEnterGoldenAge }
        assertTrue(unitView.tryActivateUnitActionUnique(unique))
        assertEquals(listOf(uniqueText), received.last().names)
        assertTrue(gameView.civView.tryDismissPolicyPicker())
        assertEquals("civ.dismissPolicyPicker", received.last().type)
        assertTrue(gameView.civView.tryDismissMoveSpies())
        assertEquals("civ.dismissMoveSpies", received.last().type)
        assertFalse(civ.goldenAges.isGoldenAge())
        assertEquals(2f, envoy.currentMovement)
        assertTrue(civ.policies.shouldOpenPolicyPicker)
        assertFalse(civ.espionageManager.dismissedShouldMoveSpies)
    }

    @Test
    fun legacySavedNewGameSetupPrefersAuthoritativeRooms() {
        val legacy = GameSetupInfo(GameParameters().apply {
            isOnlineMultiplayer = true
            simultaneousTurns = true
            authoritativeTurnsVersion = 0
        }, MapParameters())
        assertEquals(3, GameSetupInfo(legacy).gameParameters.authoritativeTurnsVersion)
        val sequential = GameSetupInfo(GameParameters().apply {
            isOnlineMultiplayer = true
            authoritativeTurnsVersion = 0
        }, MapParameters())
        assertEquals(0, GameSetupInfo(sequential).gameParameters.authoritativeTurnsVersion)
    }

}
