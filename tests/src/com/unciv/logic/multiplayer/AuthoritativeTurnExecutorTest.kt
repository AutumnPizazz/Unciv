package com.unciv.logic.multiplayer

import com.unciv.Constants
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.logic.civilization.diplomacy.DiplomacyManager
import com.unciv.logic.civilization.diplomacy.DiplomaticStatus
import com.unciv.json.json
import com.unciv.logic.GameInfo
import com.unciv.logic.city.CityFocus
import com.unciv.logic.civilization.AlertType
import com.unciv.logic.civilization.PopupAlert
import com.unciv.logic.civilization.managers.ReligionState
import com.unciv.logic.trade.Trade
import com.unciv.logic.trade.TradeOffer
import com.unciv.logic.trade.TradeOfferType
import com.unciv.models.SpyAction
import com.unciv.models.ruleset.BeliefType
import com.unciv.models.ruleset.Speed
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.ruleset.PerpetualConstruction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(BaseTestRunner::class)
class AuthoritativeTurnExecutorTest {
    @Test
    fun executionCopiesCannotMutateCheckpointParametersOrNeutralRoadOwnership() {
        val fixture = TestGame().apply { makeHexagonalMap(3) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val originalRuleset = fixture.gameInfo.gameParameters.baseRuleset
        val position = fixture.getTile(0, 0).position
        val isolated = AuthoritativeTurnExecutor.copy(fixture.gameInfo)
        isolated.gameParameters.baseRuleset = "Changed only in the execution copy"
        isolated.getCivilization(civ.civID).neutralRoads.add(position)
        assertEquals(originalRuleset, fixture.gameInfo.gameParameters.baseRuleset)
        assertTrue(civ.neutralRoads.isEmpty())
    }

    @Test
    fun skippingAUnitConfirmsItsDueFlagWithoutChangingTheClientsSelectionState() {
        val fixture = TestGame().apply { makeHexagonalMap(3) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val unit = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        val skipped = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = unit.id, name = "Skip"
        ))
        assertTrue(skipped.reason, skipped.accepted)
        assertTrue(unit.due)
        assertEquals(false, skipped.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id)!!.due)
    }

    @Test
    fun cityProductionResearchAndPolicyDecisionsUseTheConfirmedCivilization() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        civ.policies.freePolicies = 1
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val research = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "tech.choose", names = arrayListOf("Pottery")
        ))
        assertTrue(research.reason, research.accepted)
        val production = AuthoritativeTurnExecutor.execute(research.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "city.queue", cityId = city.id, name = "Warrior"
        ))
        assertTrue(production.reason, production.accepted)
        val policy = AuthoritativeTurnExecutor.execute(production.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "policy.adopt", name = "Tradition"
        ))
        assertTrue(policy.reason, policy.accepted)
        assertEquals(listOf("Pottery"), policy.gameInfo.getCivilization(civ.civID).tech.techsToResearch)
        assertTrue("Warrior" in policy.gameInfo.getCivilization(civ.civID).cities.single().cityConstructions.constructionQueue)
        assertTrue(policy.gameInfo.getCivilization(civ.civID).policies.isAdopted("Tradition"))
        assertEquals(false, civ.policies.isAdopted("Tradition"))
        assertTrue(civ.tech.techsToResearch.isEmpty())
    }

    @Test
    fun anUnaffordablePurchaseCannotSpendGoldOrCreateAUnit() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val rejected = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "city.purchase", cityId = city.id, name = "Warrior", names = arrayListOf("Gold")
        ))
        assertEquals(false, rejected.accepted)
        assertEquals(0, rejected.gameInfo.getCivilization(civ.civID).gold)
        assertEquals(0, rejected.gameInfo.getCivilization(civ.civID).units.getCivUnits().count())
    }

    @Test
    fun readinessMarksPlayersAndTurnSettlementAdvancesExactlyOnce() {
        val fixture = TestGame().apply { makeHexagonalMap(6) }
        for ((name, x) in listOf("Rome" to -4, "Egypt" to 4)) {
            val civ = fixture.addCiv(fixture.ruleset.nations.getValue(name), isPlayer = true)
            civ.playerId = name
            fixture.addCity(civ, fixture.getTile(x, 0))
            civ.tech.techsToResearch.add("Pottery")
        }
        fixture.gameInfo.currentPlayer = "Rome"
        fixture.gameInfo.currentPlayerCiv = fixture.gameInfo.getCivilization("Rome")
        val first = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(civId = "Rome", type = "turn.ready"))
        assertTrue(first.accepted)
        assertEquals(0, first.gameInfo.turns)
        assertTrue("Rome" in first.gameInfo.playersFinishedThisTurn)
        val second = AuthoritativeTurnExecutor.execute(first.gameInfo, "Egypt", TurnIntent(civId = "Egypt", type = "turn.ready"))
        assertTrue(second.accepted)
        assertEquals(0, second.gameInfo.turns)
        assertTrue("Egypt" in second.gameInfo.playersFinishedThisTurn)
        val duplicate = AuthoritativeTurnExecutor.execute(second.gameInfo, "Egypt", TurnIntent(civId = "Egypt", type = "turn.ready"))
        assertEquals(false, duplicate.accepted)
        assertEquals(0, fixture.gameInfo.turns)
        val settled = AuthoritativeTurnExecutor.settleTurn(second.gameInfo)
        assertEquals(1, settled.turns)
        assertTrue(settled.playersFinishedThisTurn.isEmpty())
        val late = AuthoritativeTurnExecutor.execute(settled, "Rome", TurnIntent(
            turn = 0, civId = "Rome", type = "unit.rename", unitId = 1, name = "Late"
        ))
        assertEquals(false, late.accepted)
        assertEquals("This request belongs to a different turn", late.reason)
    }

    @Test
    fun foundingACitySurvivesSerializationAndOnlyConsumesTheAuthoritySettler() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val settler = fixture.addUnit("Settler", civ, fixture.getTile(0, 0))
        val founded = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = settler.id, name = "FoundCity"
        ))
        assertTrue(founded.reason, founded.accepted)
        assertEquals(0, civ.cities.size)
        assertEquals(false, settler.isDestroyed)
        val restored = json().fromJson(GameInfo::class.java, json().toJson(founded.gameInfo))
        restored.setTransients()
        val restoredCiv = restored.getCivilization(civ.civID)
        assertEquals(founded.gameInfo.getCivilization(civ.civID).cities.single().id, restoredCiv.cities.single().id)
        assertEquals(null, restoredCiv.units.getUnitById(settler.id))
    }

    @Test
    fun combatRunsOnTheIsolatedCopyAndTheNextRequestUsesItsConfirmedState() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val rome = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val egypt = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        rome.playerId = "Rome"
        egypt.playerId = "Egypt"
        rome.diplomacy[egypt.civID] = DiplomacyManager(rome, egypt.civID).apply { diplomaticStatus = DiplomaticStatus.War }
        egypt.diplomacy[rome.civID] = DiplomacyManager(egypt, rome.civID).apply { diplomaticStatus = DiplomaticStatus.War }
        val attacker = fixture.addUnit("Warrior", rome, fixture.getTile(0, 0))
        val defender = fixture.addUnit("Warrior", egypt, fixture.getTile(1, 0))
        rome.cache.updateViewableTiles()
        val result = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "unit.attack", unitId = attacker.id, x = 1
        ))
        assertTrue(result.reason, result.accepted)
        assertEquals(100, defender.health)
        assertTrue(result.gameInfo.getCivilization(egypt.civID).units.getUnitById(defender.id)!!.health < 100)
        val late = AuthoritativeTurnExecutor.execute(result.gameInfo, "Egypt", TurnIntent(
            turn = 99, civId = egypt.civID, type = "unit.rename", unitId = defender.id, name = "Late"
        ))
        assertEquals(false, late.accepted)
        assertTrue(AuthoritativeTurnExecutor.execute(late.gameInfo, "Egypt", TurnIntent(
            civId = egypt.civID, type = "unit.rename", unitId = defender.id, name = "Survivor"
        )).accepted)
    }

    @Test
    fun concurrentPurchasesHaveStableIdentitiesAndRejectedRequestsDoNotPoisonTheCheckpoint() {
        val fixture = TestGame().apply { makeHexagonalMap(6) }
        for ((name, x) in listOf("Rome" to -4, "Egypt" to 4)) {
            val civ = fixture.addCiv(fixture.ruleset.nations.getValue(name), isPlayer = true)
            civ.playerId = name
            fixture.addCity(civ, fixture.getTile(x, 0))
            civ.addGold(1000)
        }
        var state = fixture.gameInfo
        for (name in listOf("Rome", "Egypt")) {
            val purchased = AuthoritativeTurnExecutor.execute(state, name, TurnIntent(
                civId = name, type = "city.purchase", cityId = state.getCivilization(name).cities.single().id,
                name = "Warrior", names = arrayListOf("Gold")
            ))
            assertTrue(purchased.reason, purchased.accepted)
            state = purchased.gameInfo
        }
        val rome = state.getCivilization("Rome").units.getCivUnits().single()
        val egypt = state.getCivilization("Egypt").units.getCivUnits().single()
        assertTrue(rome.id != egypt.id)
        state = json().fromJson(GameInfo::class.java, json().toJson(state))
        state.setTransients()
        assertEquals(rome.id, state.getCivilization("Rome").units.getCivUnits().single().id)
        assertEquals(egypt.id, state.getCivilization("Egypt").units.getCivUnits().single().id)
        val rejected = AuthoritativeTurnExecutor.execute(state, "Egypt", TurnIntent(
            civId = "Rome", type = "unit.rename", unitId = rome.id, name = "Stolen"
        ))
        assertEquals(false, rejected.accepted)
        val renamed = AuthoritativeTurnExecutor.execute(rejected.gameInfo, "Egypt", TurnIntent(
            civId = "Egypt", type = "unit.rename", unitId = egypt.id, name = "Egyptian"
        ))
        assertTrue(renamed.accepted)
        assertEquals("Egyptian", renamed.gameInfo.getCivilization("Egypt").units.getUnitById(egypt.id)!!.instanceName)
        assertEquals(null, rome.instanceName)
    }

    @Test
    fun renameThenMoveExecutesOnTheAuthorityWithoutMutatingThePlayersCheckpoint() {
        val fixture = TestGame().apply { makeHexagonalMap(3) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val unit = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        val checkpoint = fixture.gameInfo
        val rename = AuthoritativeTurnExecutor.execute(checkpoint, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.rename", unitId = unit.id, name = "Vanguard"
        ))
        assertTrue(rename.accepted)
        assertEquals(null, unit.instanceName)
        val moved = AuthoritativeTurnExecutor.execute(rename.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.move", unitId = unit.id, x = 1
        ))
        assertTrue(moved.accepted)
        val authoritative = moved.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id)!!
        assertEquals("Vanguard", authoritative.instanceName)
        assertEquals(fixture.getTile(1, 0).position, authoritative.currentTile.position)
        assertEquals(fixture.getTile(0, 0).position, unit.currentTile.position)
    }

    @Test
    fun promotionsUpgradesAndDisbandingExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val tile = fixture.getTile(0, 0)
        val city = fixture.addCity(civ, tile)
        val secondTile = fixture.getTile(1, 0)
        city.expansion.takeOwnership(secondTile)
        civ.tech.addTechnology("Construction", false)
        civ.addGold(1000)
        val targetName = "Composite Bowman"
        val unit = fixture.addUnit("Archer", civ, tile)
        val disbandCandidate = fixture.addUnit("Warrior", civ, secondTile)
        unit.promotions.XP = 10
        unit.currentMovement = unit.getMaxMovement().toFloat()

        val promoted = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.promote", unitId = unit.id, names = arrayListOf("Accuracy I")
        ))
        assertTrue(promoted.reason, promoted.accepted)
        val promotedUnit = promoted.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id)!!
        assertTrue("Accuracy I" in promotedUnit.promotions.promotions)
        assertTrue(unit.promotions.promotions.isEmpty())

        val upgraded = AuthoritativeTurnExecutor.execute(promoted.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.upgrade", unitId = unit.id, name = targetName
        ))
        assertTrue(upgraded.reason, upgraded.accepted)
        val upgradedUnit = upgraded.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id)!!
        assertEquals(targetName, upgradedUnit.name)
        assertEquals("Archer", unit.name)
        assertTrue(upgraded.gameInfo.getCivilization(civ.civID).gold < 1000)

        val upgradedAgain = AuthoritativeTurnExecutor.execute(upgraded.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.upgrade", unitId = unit.id, name = targetName
        ))
        assertFalse(upgradedAgain.accepted)

        val disbanded = AuthoritativeTurnExecutor.execute(upgraded.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.disband", unitId = disbandCandidate.id
        ))
        assertTrue(disbanded.reason, disbanded.accepted)
        assertNull(disbanded.gameInfo.getCivilization(civ.civID).units.getUnitById(disbandCandidate.id))
        assertTrue(upgraded.gameInfo.getCivilization(civ.civID).units.getUnitById(disbandCandidate.id) != null)
        assertFalse(disbandCandidate.isDestroyed)
        assertTrue(upgraded.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id) != null)
    }

    @Test
    fun allEligibleUnitsUpgradeTogetherAndInsufficientGoldRejectsTheWholeRequest() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val tile = fixture.getTile(0, 0)
        val city = fixture.addCity(civ, tile)
        val secondTile = fixture.getTile(1, 0)
        city.expansion.takeOwnership(secondTile)
        civ.tech.addTechnology("Construction", false)
        val targetName = "Composite Bowman"
        val first = fixture.addUnit("Archer", civ, tile)
        val second = fixture.addUnit("Archer", civ, secondTile)
        civ.addGold(1)

        val rejected = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.upgrade", unitId = first.id, name = targetName, flag = true
        ))
        assertFalse(rejected.accepted)
        assertEquals("Archer", rejected.gameInfo.getCivilization(civ.civID).units.getUnitById(first.id)!!.name)
        assertEquals("Archer", rejected.gameInfo.getCivilization(civ.civID).units.getUnitById(second.id)!!.name)

        civ.addGold(5000)
        val upgraded = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.upgrade", unitId = first.id, name = targetName, flag = true
        ))
        assertTrue(upgraded.reason, upgraded.accepted)
        assertEquals(targetName, upgraded.gameInfo.getCivilization(civ.civID).units.getUnitById(first.id)!!.name)
        assertEquals(targetName, upgraded.gameInfo.getCivilization(civ.civID).units.getUnitById(second.id)!!.name)
    }

    @Test
    fun workerImprovementsRoadConnectionsAndSwapsRunOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val workerTile = fixture.getTile(1, 0)
        city.expansion.takeOwnership(workerTile)
        civ.tech.addTechnology("Agriculture", false)
        civ.tech.addTechnology("The Wheel", false)
        val worker = fixture.addUnit("Worker", civ, workerTile)
        worker.updateVisibleTiles()

        val started = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.improvement", unitId = worker.id, name = "Farm"
        ))
        assertTrue(started.reason, started.accepted)
        val startedWorker = started.gameInfo.getCivilization(civ.civID).units.getUnitById(worker.id)!!
        assertEquals("Farm", startedWorker.currentTile.improvementInProgress)
        assertNull(worker.currentTile.improvementInProgress)

        val stopped = AuthoritativeTurnExecutor.execute(started.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.stopImprovement", unitId = worker.id
        ))
        assertTrue(stopped.reason, stopped.accepted)
        val stoppedWorker = stopped.gameInfo.getCivilization(civ.civID).units.getUnitById(worker.id)!!
        assertNull(stoppedWorker.currentTile.improvementInProgress)

        val roadDestination = fixture.getTile(2, 0)
        val road = AuthoritativeTurnExecutor.execute(stopped.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.road", unitId = worker.id, x = roadDestination.position.x, y = roadDestination.position.y
        ))
        assertTrue(road.reason, road.accepted)
        val roadWorker = road.gameInfo.getCivilization(civ.civID).units.getUnitById(worker.id)!!
        assertTrue(roadWorker.automated)
        assertEquals(Constants.connectRoadAction, roadWorker.action)
        assertEquals(roadDestination.position, roadWorker.automatedRoadConnectionDestination)
        assertEquals("Road", roadWorker.currentTile.improvementInProgress)
        assertFalse(worker.automated)
        assertNull(worker.automatedRoadConnectionDestination)

        val swapA = fixture.getTile(0, 1)
        val swapB = swapA.neighbors.first { !it.isWater && !it.getUnits().any() }
        val first = fixture.addUnit("Warrior", civ, swapA)
        val second = fixture.addUnit("Warrior", civ, swapB)
        first.updateVisibleTiles()
        second.updateVisibleTiles()
        val swapped = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.swap", unitId = first.id,
            x = swapB.position.x, y = swapB.position.y, flag = true
        ))
        assertTrue(swapped.reason, swapped.accepted)
        assertEquals(swapB.position,
            swapped.gameInfo.getCivilization(civ.civID).units.getUnitById(first.id)!!.currentTile.position)
        assertEquals(swapA.position,
            swapped.gameInfo.getCivilization(civ.civID).units.getUnitById(second.id)!!.currentTile.position)
        assertEquals(swapA.position, first.currentTile.position)
        assertEquals(swapB.position, second.currentTile.position)
    }

    @Test
    fun basicUnitFlagActionsAreAppliedByTheAuthority() {
        val fixture = TestGame().apply { makeHexagonalMap(3) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val unit = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        val fortified = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = unit.id, name = "Fortify"
        ))
        assertTrue(fortified.reason, fortified.accepted)
        assertEquals("Fortify",
            fortified.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id)!!.action)
        assertNull(unit.action)
        val reset = AuthoritativeTurnExecutor.execute(fortified.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.resetAction", unitId = unit.id
        ))
        assertTrue(reset.reason, reset.accepted)
        assertNull(reset.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id)!!.action)
        assertEquals("Fortify",
            fortified.gameInfo.getCivilization(civ.civID).units.getUnitById(unit.id)!!.action)
    }

    @Test
    fun cityQueueAndAllCityQueueOperationsExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(6) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val secondCity = fixture.addCity(civ, fixture.getTile(2, 0))
        city.cityConstructions.editQueue { clear() }
        secondCity.cityConstructions.editQueue { clear() }

        val added = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.queue", name = "Warrior"
        ))
        assertTrue(added.reason, added.accepted)
        val addedUnit = AuthoritativeTurnExecutor.execute(added.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.queue", name = "Worker"
        ))
        assertTrue(addedUnit.reason, addedUnit.accepted)
        assertEquals(listOf("Warrior", "Worker"),
            addedUnit.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }.cityConstructions.constructionQueue)
        val raised = AuthoritativeTurnExecutor.execute(addedUnit.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.queueRaise", index = 1
        ))
        assertTrue(raised.reason, raised.accepted)
        assertEquals(listOf("Worker", "Warrior"),
            raised.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }.cityConstructions.constructionQueue)
        val removed = AuthoritativeTurnExecutor.execute(raised.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.queueRemove", index = 0
        ))
        assertTrue(removed.reason, removed.accepted)
        assertEquals(listOf("Warrior"),
            removed.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }.cityConstructions.constructionQueue)
        assertTrue(city.cityConstructions.constructionQueue.isEmpty())
        assertTrue(secondCity.cityConstructions.constructionQueue.isEmpty())

        val allAdded = AuthoritativeTurnExecutor.execute(removed.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "civ.addConstructionAll", name = "Warrior"
        ))
        assertTrue(allAdded.reason, allAdded.accepted)
        for (resultCity in allAdded.gameInfo.getCivilization(civ.civID).cities)
            assertTrue("Warrior" in resultCity.cityConstructions.constructionQueue)
        val allRemoved = AuthoritativeTurnExecutor.execute(allAdded.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "civ.removeConstructionAll", name = "Warrior"
        ))
        assertTrue(allRemoved.reason, allRemoved.accepted)
        for (resultCity in allRemoved.gameInfo.getCivilization(civ.civID).cities) {
            assertTrue("Warrior" !in resultCity.cityConstructions.constructionQueue)
            assertTrue(resultCity.cityConstructions.constructionQueue.isEmpty()
                || resultCity.cityConstructions.constructionQueue == listOf(PerpetualConstruction.Idle.name))
        }
    }

    @Test
    fun cityTileAndCitizenActionsExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(5) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val city = fixture.addCity(civ, fixture.getTile(0, 0), initialPopulation = 2)
        civ.addGold(1000)
        val unownedTile = fixture.getTile(2, 0)
        assertNull(unownedTile.getCity())

        val bought = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.buyTile",
            x = unownedTile.position.x, y = unownedTile.position.y
        ))
        assertTrue(bought.reason, bought.accepted)
        assertEquals(city.id, bought.gameInfo.tileMap[2, 0].getCity()?.id)
        assertNull(fixture.getTile(2, 0).getCity())
        assertTrue(bought.gameInfo.getCivilization(civ.civID).gold < 1000)
        assertEquals(1000, civ.gold)

        val ownedTile = fixture.getTile(1, 0)
        city.expansion.takeOwnership(ownedTile)
        city.clearWorkedTiles()
        val worked = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.workTile",
            x = ownedTile.position.x, y = ownedTile.position.y, flag = true
        ))
        assertTrue(worked.reason, worked.accepted)
        val workedCity = worked.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }
        assertTrue(workedCity.isWorked(workedCity.getCenterTile().tileMap[1, 0]))
        assertTrue(workedCity.lockedTiles.contains(ownedTile.position))
        assertFalse(city.isWorked(ownedTile))

        val stopped = AuthoritativeTurnExecutor.execute(worked.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.stopWorkingTile",
            x = ownedTile.position.x, y = ownedTile.position.y
        ))
        assertTrue(stopped.reason, stopped.accepted)
        val stoppedCity = stopped.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }
        assertFalse(stoppedCity.isWorked(stoppedCity.getCenterTile().tileMap[1, 0]))

        val focused = AuthoritativeTurnExecutor.execute(stopped.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.focus", name = CityFocus.GoldFocus.name
        ))
        assertTrue(focused.reason, focused.accepted)
        assertEquals(CityFocus.GoldFocus,
            focused.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }.getCityFocus())
        val avoided = AuthoritativeTurnExecutor.execute(focused.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.avoidGrowth", flag = true
        ))
        assertTrue(avoided.reason, avoided.accepted)
        assertTrue(avoided.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }.avoidGrowth)
        assertEquals(CityFocus.NoFocus, city.getCityFocus())
        assertFalse(city.avoidGrowth)
    }

    @Test
    fun cityBuildingsSpecialistsRenamingAndAnnexExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val city = fixture.addCity(civ, fixture.getTile(0, 0), initialPopulation = 2)
        city.cityConstructions.addBuilding("Amphitheater")
        city.clearWorkedTiles()

        val assigned = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.specialist", name = "Artist", index = 1
        ))
        assertTrue(assigned.reason, assigned.accepted)
        val assignedCity = assigned.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }
        assertEquals(1, assignedCity.population.specialistAllocations["Artist"])
        assertTrue(assignedCity.manualSpecialists)
        assertTrue(city.population.specialistAllocations.isEmpty())
        val unassigned = AuthoritativeTurnExecutor.execute(assigned.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.specialist", name = "Artist", index = -1
        ))
        assertTrue(unassigned.reason, unassigned.accepted)
        val unassignedCity = unassigned.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }
        assertEquals(0, unassignedCity.population.specialistAllocations["Artist"])

        val sold = AuthoritativeTurnExecutor.execute(unassigned.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.sellBuilding", name = "Amphitheater"
        ))
        assertTrue(sold.reason, sold.accepted)
        val soldCity = sold.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }
        assertFalse(soldCity.cityConstructions.isBuilt("Amphitheater"))
        assertTrue(sold.gameInfo.getCivilization(civ.civID).gold > 0)
        assertTrue(city.cityConstructions.isBuilt("Amphitheater"))
        assertEquals(0, civ.gold)

        city.isPuppet = true
        val renamed = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.rename", name = "Nova"
        ))
        assertTrue(renamed.reason, renamed.accepted)
        val renamedCity = renamed.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }
        assertEquals("Nova", renamedCity.name)
        val annexed = AuthoritativeTurnExecutor.execute(renamed.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, cityId = city.id, type = "city.annex"
        ))
        assertTrue(annexed.reason, annexed.accepted)
        assertFalse(annexed.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }.isPuppet)
        assertTrue(city.isPuppet)
        assertTrue(city.name != "Nova")
    }


    @Test
    fun spyMovementAndActionsExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(5) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val scout = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        scout.updateVisibleTiles()
        val spy = civ.espionageManager.addSpy()

        val moved = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "spy.move", name = spy.name, cityId = city.id
        ))
        assertTrue(moved.reason, moved.accepted)
        val movedSpy = moved.gameInfo.getCivilization(civ.civID).espionageManager.spyList
            .first { it.name == spy.name }
        assertEquals(SpyAction.Moving, movedSpy.action)
        assertTrue(spy.isIdle())

        val counter = AuthoritativeTurnExecutor.execute(moved.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "spy.action", name = spy.name,
            names = arrayListOf(SpyAction.CounterIntelligence.name)
        ))
        assertTrue(counter.reason, counter.accepted)
        val counterSpy = counter.gameInfo.getCivilization(civ.civID).espionageManager.spyList
            .first { it.name == spy.name }
        assertEquals(SpyAction.CounterIntelligence, counterSpy.action)
        assertEquals(10, counterSpy.turnsRemainingForAction)
        assertEquals(SpyAction.Moving, moved.gameInfo.getCivilization(civ.civID)
            .espionageManager.spyList.first { it.name == spy.name }.action)

        val hidden = AuthoritativeTurnExecutor.execute(counter.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "spy.move", name = spy.name, cityId = ""
        ))
        assertTrue(hidden.reason, hidden.accepted)
        assertTrue(hidden.gameInfo.getCivilization(civ.civID).espionageManager.spyList
            .first { it.name == spy.name }.isIdle())

        val coupRejected = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "spy.action", name = spy.name,
            names = arrayListOf(SpyAction.Coup.name)
        ))
        assertFalse(coupRejected.accepted)
        assertTrue(spy.isIdle())
    }


    @Test
    fun groupMovementAndStrategicAttacksExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(6) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val first = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        val second = fixture.addUnit("Warrior", civ, fixture.getTile(0, 1))
        val target = fixture.getTile(2, 0)
        val moved = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.groupMove",
            unitIds = arrayListOf(first.id, second.id), x = target.position.x, y = target.position.y
        ))
        assertTrue(moved.reason, moved.accepted)
        assertTrue(moved.gameInfo.getCivilization(civ.civID).units.getUnitById(first.id)!!.currentTile != fixture.getTile(0, 0) ||
            moved.gameInfo.getCivilization(civ.civID).units.getUnitById(second.id)!!.currentTile != fixture.getTile(0, 1))
        assertEquals(fixture.getTile(0, 0).position, first.currentTile.position)
        assertEquals(fixture.getTile(0, 1).position, second.currentTile.position)

        val nukeFixture = TestGame().apply { makeHexagonalMap(4) }
        val nukeCiv = nukeFixture.addCiv(nukeFixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        nukeCiv.playerId = "player-a"
        nukeFixture.addCity(nukeCiv, nukeFixture.getTile(0, 0))
        val spotter = nukeFixture.addUnit("Warrior", nukeCiv, nukeFixture.getTile(0, 0))
        spotter.updateVisibleTiles()
        val bomb = nukeFixture.addUnit("Atomic Bomb", nukeCiv, nukeFixture.getTile(0, 0))
        val nuked = AuthoritativeTurnExecutor.execute(nukeFixture.gameInfo, "player-a", TurnIntent(
            civId = nukeCiv.civID, type = "unit.nuke", unitId = bomb.id, x = 1, y = 0
        ))
        assertTrue(nuked.reason, nuked.accepted)
        assertNull(nuked.gameInfo.getCivilization(nukeCiv.civID).units.getUnitById(bomb.id))
        assertFalse(bomb.isDestroyed)

        val sweepFixture = TestGame().apply { makeHexagonalMap(4) }
        val sweepCiv = sweepFixture.addCiv(sweepFixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        sweepCiv.playerId = "player-a"
        sweepFixture.addCity(sweepCiv, sweepFixture.getTile(0, 0))
        val bomber = sweepFixture.addUnit("Bomber", sweepCiv, sweepFixture.getTile(0, 0))
        val sweeps = AuthoritativeTurnExecutor.execute(sweepFixture.gameInfo, "player-a", TurnIntent(
            civId = sweepCiv.civID, type = "unit.airSweep", unitId = bomber.id, x = 1, y = 0
        ))
        assertTrue(sweeps.reason, sweeps.accepted)
        assertEquals(1, sweeps.gameInfo.getCivilization(sweepCiv.civID).units.getUnitById(bomber.id)!!.attacksThisTurn)
        assertEquals(0, bomber.attacksThisTurn)
    }

    @Test
    fun unitAutomationGlobalSliderAndDefaultPromotionsRunOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val scout = fixture.addUnit("Scout", civ, fixture.getTile(0, 0))
        val explored = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = scout.id, name = "Explore"
        ))
        assertTrue(explored.reason, explored.accepted)
        assertFalse(scout.isExploring())

        val warrior = fixture.addUnit("Warrior", civ, fixture.getTile(0, 1))
        val automated = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = warrior.id, name = "Automate"
        ))
        assertTrue(automated.reason, automated.accepted)
        assertFalse(warrior.isAutomated())

        val slider = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "civ.goldToScience", index = 50
        ))
        assertTrue(slider.reason, slider.accepted)
        assertEquals(0.5f, slider.gameInfo.getCivilization(civ.civID).tech.goldPercentConvertedToScience)
        assertEquals(0.6f, civ.tech.goldPercentConvertedToScience)

        val promotionFixture = TestGame().apply { makeHexagonalMap(4) }
        val promotionCiv = promotionFixture.addCiv(promotionFixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        promotionCiv.playerId = "player-a"
        val city = promotionFixture.addCity(promotionCiv, promotionFixture.getTile(0, 0))
        val archer = promotionFixture.addUnit("Archer", promotionCiv, promotionFixture.getTile(0, 0))
        archer.promotions.XP = 10
        val promoted = AuthoritativeTurnExecutor.execute(promotionFixture.gameInfo, "player-a", TurnIntent(
            civId = promotionCiv.civID, type = "unit.promote", unitId = archer.id,
            names = arrayListOf("Accuracy I"), flag = true
        ))
        assertTrue(promoted.reason, promoted.accepted)
        val promotedCity = promoted.gameInfo.getCivilization(promotionCiv.civID).cities.first { it.id == city.id }
        assertEquals(true, promotedCity.unitShouldUseSavedPromotion["Archer"])
        assertTrue(promotedCity.unitToPromotions.getValue("Archer").promotions.contains("Accuracy I"))
        assertTrue(city.unitShouldUseSavedPromotion.isEmpty())
    }


    @Test
    fun greatPersonSelectionAndUnitHurryActionsExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        fixture.addCity(civ, fixture.getTile(0, 0))
        civ.greatPeople.freeGreatPeople = 1
        val option = civ.greatPeople.getFreeGreatPersonOptions().single { it.name == "Great Scientist" }
        val unitsBefore = civ.units.getCivUnitsSize()
        val chosen = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "civ.chooseGreatPerson", name = option.name
        ))
        assertTrue(chosen.reason, chosen.accepted)
        val chosenCiv = chosen.gameInfo.getCivilization(civ.civID)
        assertEquals(0, chosenCiv.greatPeople.freeGreatPeople)
        assertEquals(unitsBefore + 1, chosenCiv.units.getCivUnitsSize())
        assertEquals(1, civ.greatPeople.freeGreatPeople)

        val scientistFixture = TestGame().apply { makeHexagonalMap(4) }
        val scientistCiv = scientistFixture.addCiv(scientistFixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        scientistCiv.playerId = "player-a"
        scientistFixture.addCity(scientistCiv, scientistFixture.getTile(0, 0))
        scientistCiv.tech.techsToResearch.add("Pottery")
        scientistCiv.tech.updateResearchProgress()
        val scientist = scientistFixture.addUnit("Great Scientist", scientistCiv, scientistFixture.getTile(0, 0))
        val hurried = AuthoritativeTurnExecutor.execute(scientistFixture.gameInfo, "player-a", TurnIntent(
            civId = scientistCiv.civID, type = "unit.action", unitId = scientist.id, name = "HurryResearch"
        ))
        assertTrue(hurried.reason, hurried.accepted)
        assertNull(hurried.gameInfo.getCivilization(scientistCiv.civID).units.getUnitById(scientist.id))
        assertFalse(scientist.isDestroyed)
    }


    @Test
    fun diplomacyAndTradeExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val rome = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val egypt = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        rome.playerId = "Rome"
        egypt.playerId = "Egypt"
        rome.diplomacy[egypt.civID] = DiplomacyManager(rome, egypt.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        egypt.diplomacy[rome.civID] = DiplomacyManager(egypt, rome.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        fixture.addCity(rome, fixture.getTile(0, 0))
        fixture.addCity(egypt, fixture.getTile(2, 0))
        rome.addGold(1000)

        val friendship = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "diplomacy.friendship", name = egypt.civID
        ))
        assertTrue(friendship.reason, friendship.accepted)
        assertTrue(friendship.gameInfo.getCivilization(egypt.civID).popupAlerts
            .any { it.type == AlertType.DeclarationOfFriendship && it.value == rome.civID })
        assertTrue(egypt.popupAlerts.none { it.type == AlertType.DeclarationOfFriendship && it.value == rome.civID })

        val speed = fixture.gameInfo.speed
        val trade = Trade().apply {
            theirOffers.add(TradeOffer(Constants.flatGold, TradeOfferType.Gold, 100, speed))
        }
        val proposed = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "trade.propose", name = egypt.civID, trade = trade.clone()
        ))
        assertTrue(proposed.reason, proposed.accepted)
        assertTrue(proposed.gameInfo.getCivilization(egypt.civID).tradeRequests
            .any { it.requestingCiv == rome.civID })
        assertTrue(egypt.tradeRequests.isEmpty())
        assertTrue(rome.gold == 1000)

        val accepted = AuthoritativeTurnExecutor.execute(proposed.gameInfo, "Egypt", TurnIntent(
            civId = egypt.civID, type = "trade.accept", name = rome.civID, trade = trade.clone()
        ))
        assertTrue(accepted.reason, accepted.accepted)
        assertEquals(900, accepted.gameInfo.getCivilization(rome.civID).gold)
        assertEquals(100, accepted.gameInfo.getCivilization(egypt.civID).gold)
        assertTrue(accepted.gameInfo.getCivilization(egypt.civID).tradeRequests.isEmpty())
        assertEquals(1000, rome.gold)
        assertEquals(0, egypt.gold)

        val retracted = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "trade.propose", name = egypt.civID, trade = trade.clone()
        ))
        assertTrue(retracted.accepted)
        val retract = AuthoritativeTurnExecutor.execute(retracted.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "trade.retract", name = egypt.civID
        ))
        assertTrue(retract.reason, retract.accepted)
        assertTrue(retract.gameInfo.getCivilization(egypt.civID).tradeRequests.isEmpty())

        val war = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "diplomacy.declareWar", name = egypt.civID
        ))
        assertTrue(war.reason, war.accepted)
        assertTrue(war.gameInfo.getCivilization(rome.civID).isAtWarWith(
            war.gameInfo.getCivilization(egypt.civID)))
        assertFalse(rome.isAtWarWith(egypt))
    }


    @Test
    fun religionActionsBeliefsAndReligionFoundingRunOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(8) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val city = fixture.addCity(civ, fixture.getTile(0, 0))
        val enhancerCity = fixture.addCity(civ, fixture.getTile(2, 0))
        val missionCity = fixture.addCity(civ, fixture.getTile(0, 2))
        val heresyCity = fixture.addCity(civ, fixture.getTile(-2, 0))
        val pantheonBelief = fixture.ruleset.beliefs.values.first { it.type == BeliefType.Pantheon }
        val founderBelief = fixture.ruleset.beliefs.values.first { it.type == BeliefType.Founder }
        val followers = fixture.ruleset.beliefs.values.filter { it.type == BeliefType.Follower }.sortedBy { it.name }
        val followerBelief = followers[0]
        val secondFollowerBelief = followers[1]
        val enhancerBelief = fixture.ruleset.beliefs.values.first { it.type == BeliefType.Enhancer }
        val foreignCiv = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        val foreignReligion = fixture.addReligion(foreignCiv)
        val prophet = fixture.addUnit("Great Prophet", civ, fixture.getTile(0, 0))
        val enhancerProphet = fixture.addUnit("Great Prophet", civ, fixture.getTile(2, 0))
        val missionary = fixture.addUnit("Missionary", civ, fixture.getTile(0, 2))
        val inquisitor = fixture.addUnit("Inquisitor", civ, fixture.getTile(-2, 0))
        assertTrue(enhancerCity.id != city.id)
        missionCity.religion.addPressure(foreignReligion.name, 200, false)
        heresyCity.religion.addPressure(foreignReligion.name, 200, false)
        civ.religionManager.storedFaith = civ.religionManager.faithForPantheon() + 100

        val pantheon = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "religion.pantheon", names = arrayListOf(pantheonBelief.name)
        ))
        assertTrue(pantheon.reason, pantheon.accepted)
        val pantheonCiv = pantheon.gameInfo.getCivilization(civ.civID)
        assertEquals(ReligionState.Pantheon, pantheonCiv.religionManager.religionState)
        assertTrue(pantheonCiv.religionManager.religion!!.hasBelief(pantheonBelief.name))
        assertEquals(ReligionState.None, civ.religionManager.religionState)
        assertFalse(AuthoritativeTurnExecutor.execute(pantheon.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "religion.pantheon", names = arrayListOf(followerBelief.name)
        )).accepted)

        val prophetUsed = AuthoritativeTurnExecutor.execute(pantheon.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = prophet.id, name = "FoundReligion"
        ))
        assertTrue(prophetUsed.reason, prophetUsed.accepted)
        assertEquals(ReligionState.FoundingReligion,
            prophetUsed.gameInfo.getCivilization(civ.civID).religionManager.religionState)
        assertNull(prophetUsed.gameInfo.getCivilization(civ.civID).units.getUnitById(prophet.id))
        assertFalse(prophet.isDestroyed)

        val rejectedFounding = AuthoritativeTurnExecutor.execute(prophetUsed.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "religion.found", name = "Buddhism", value = "Solar Faith",
            names = arrayListOf(founderBelief.name)
        ))
        assertFalse(rejectedFounding.accepted)
        val icon = fixture.ruleset.religions.first { it !in prophetUsed.gameInfo.religions }
        val founded = AuthoritativeTurnExecutor.execute(prophetUsed.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "religion.found", name = icon, value = "Solar Faith",
            names = arrayListOf(founderBelief.name, followerBelief.name)
        ))
        assertTrue(founded.reason, founded.accepted)
        val foundedCiv = founded.gameInfo.getCivilization(civ.civID)
        assertEquals(ReligionState.Religion, foundedCiv.religionManager.religionState)
        assertEquals("Solar Faith", foundedCiv.religionManager.religion!!.displayName)
        assertEquals(icon, foundedCiv.religionManager.religion!!.name)
        assertTrue(foundedCiv.religionManager.religion!!.hasBelief(followerBelief.name))
        assertTrue(founded.gameInfo.getCivilization(civ.civID).cities.first { it.id == city.id }
            .religion.religionThisIsTheHolyCityOf == icon)
        assertEquals(ReligionState.FoundingReligion, prophetUsed.gameInfo.getCivilization(civ.civID)
            .religionManager.religionState)

        val enhanceUsed = AuthoritativeTurnExecutor.execute(founded.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = enhancerProphet.id, name = "EnhanceReligion"
        ))
        assertTrue(enhanceUsed.reason, enhanceUsed.accepted)
        assertEquals(ReligionState.EnhancingReligion,
            enhanceUsed.gameInfo.getCivilization(civ.civID).religionManager.religionState)
        val enhanced = AuthoritativeTurnExecutor.execute(enhanceUsed.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "religion.enhance",
            names = arrayListOf(enhancerBelief.name, secondFollowerBelief.name)
        ))
        assertTrue(enhanced.reason, enhanced.accepted)
        assertEquals(ReligionState.EnhancedReligion,
            enhanced.gameInfo.getCivilization(civ.civID).religionManager.religionState)
        assertTrue(enhanced.gameInfo.getCivilization(civ.civID).religionManager.religion!!
            .hasBelief(enhancerBelief.name))
        assertEquals(ReligionState.EnhancingReligion,
            enhanceUsed.gameInfo.getCivilization(civ.civID).religionManager.religionState)

        val missionUnit = enhanced.gameInfo.getCivilization(civ.civID).units.getCivUnits()
            .first { it.name == "Missionary" }
        assertTrue(missionUnit.currentTile == enhanced.gameInfo.getCivilization(civ.civID)
            .cities.first { it.id == missionCity.id }.getCenterTile())
        missionUnit.religion = icon
        val spread = AuthoritativeTurnExecutor.execute(enhanced.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = missionary.id, name = "SpreadReligion"
        ))
        assertTrue(spread.reason, spread.accepted)
        assertTrue(spread.gameInfo.getCivilization(civ.civID).cities.first { it.id == missionCity.id }
            .religion.getPressures()[icon] > 0)
        assertEquals(0, missionCity.religion.getPressures()[icon])

        val foreignPressure = enhanced.gameInfo.getCivilization(civ.civID)
            .cities.first { it.id == heresyCity.id }.religion.getPressures()[foreignReligion.name]
        assertTrue(foreignPressure > 0)
        val inquisitorUnit = enhanced.gameInfo.getCivilization(civ.civID).units.getCivUnits()
            .first { it.name == "Inquisitor" }
        inquisitorUnit.religion = icon
        val removed = AuthoritativeTurnExecutor.execute(enhanced.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = inquisitor.id, name = "RemoveHeresy"
        ))
        assertTrue(removed.reason, removed.accepted)
        assertEquals(0, removed.gameInfo.getCivilization(civ.civID).cities.first { it.id == heresyCity.id }
            .religion.getPressures()[foreignReligion.name])
        assertNull(removed.gameInfo.getCivilization(civ.civID).units.getUnitById(inquisitor.id))
    }

    @Test
    fun diplomaticVotesAndResultDismissalRunOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(6) }
        val rome = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val egypt = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        rome.playerId = "Rome"
        egypt.playerId = "Egypt"
        rome.diplomacy[egypt.civID] = DiplomacyManager(rome, egypt.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        egypt.diplomacy[rome.civID] = DiplomacyManager(egypt, rome.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        fixture.addCity(rome, fixture.getTile(0, 0))
        fixture.addCity(egypt, fixture.getTile(2, 0))
        rome.addFlag(com.unciv.logic.civilization.CivFlags.TurnsTillNextDiplomaticVote.name, 0)
        val vote = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "civ.diplomaticVote", name = egypt.civID
        ))
        assertTrue(vote.reason, vote.accepted)
        assertEquals(egypt.civID, vote.gameInfo.diplomaticVictoryVotesCast[rome.civID])
        assertFalse(fixture.gameInfo.diplomaticVictoryVotesCast.containsKey(rome.civID))
        val duplicate = AuthoritativeTurnExecutor.execute(vote.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "civ.diplomaticVote", name = ""
        ))
        assertFalse(duplicate.accepted)
        val invalid = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "civ.diplomaticVote", name = "Missing"
        ))
        assertFalse(invalid.accepted)
        assertTrue(fixture.gameInfo.civilizations.map { it.civID }.all { it != "Missing" })

        val abstainFixture = TestGame().apply { makeHexagonalMap(6) }
        val a = abstainFixture.addCiv(abstainFixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val b = abstainFixture.addCiv(abstainFixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        a.playerId = "Rome"
        b.playerId = "Egypt"
        a.diplomacy[b.civID] = DiplomacyManager(a, b.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        b.diplomacy[a.civID] = DiplomacyManager(b, a.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        abstainFixture.addCity(a, abstainFixture.getTile(0, 0))
        abstainFixture.addCity(b, abstainFixture.getTile(2, 0))
        a.addFlag(com.unciv.logic.civilization.CivFlags.TurnsTillNextDiplomaticVote.name, 0)
        val abstained = AuthoritativeTurnExecutor.execute(abstainFixture.gameInfo, "Rome", TurnIntent(
            civId = a.civID, type = "civ.diplomaticVote", name = ""
        ))
        assertTrue(abstained.accepted)
        assertTrue(abstained.gameInfo.diplomaticVictoryVotesCast.containsKey(a.civID))
        assertNull(abstained.gameInfo.diplomaticVictoryVotesCast[a.civID])

        rome.addFlag(com.unciv.logic.civilization.CivFlags.ShowDiplomaticVotingResults.name, 0)
        val dismissed = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "civ.dismissDiplomaticVotingResults"
        ))
        assertTrue(dismissed.reason, dismissed.accepted)
        assertFalse(dismissed.gameInfo.getCivilization(rome.civID).shouldShowDiplomaticVotingResults())
        assertTrue(rome.shouldShowDiplomaticVotingResults())
    }


    @Test
    fun conqueringACityCreatesAnAuthorityAlertAndResolvesItOnTheCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val rome = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val egypt = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        rome.playerId = "Rome"
        egypt.playerId = "Egypt"
        rome.diplomacy[egypt.civID] = DiplomacyManager(rome, egypt.civID).apply { diplomaticStatus = DiplomaticStatus.War }
        egypt.diplomacy[rome.civID] = DiplomacyManager(egypt, rome.civID).apply { diplomaticStatus = DiplomaticStatus.War }
        val city = fixture.addCity(egypt, fixture.getTile(0, 0), initialPopulation = 1)
        city.health = 1
        val attacker = fixture.addUnit("Warrior", rome, fixture.getTile(1, 0))
        rome.cache.updateViewableTiles()

        val attacked = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "unit.attack", unitId = attacker.id, x = 0, y = 0
        ))
        assertTrue(attacked.reason, attacked.accepted)
        val romeAfter = attacked.gameInfo.getCivilization(rome.civID)
        assertTrue(romeAfter.popupAlerts.any { it.type == AlertType.CityConquered && it.value == city.id })
        assertTrue(rome.popupAlerts.none { it.type == AlertType.CityConquered })
        val invalidDismiss = AuthoritativeTurnExecutor.execute(attacked.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "alert.resolve", name = AlertType.CityConquered.name,
            value = city.id, names = arrayListOf("dismiss")
        ))
        assertFalse(invalidDismiss.accepted)

        val puppeted = AuthoritativeTurnExecutor.execute(attacked.gameInfo, "Rome", TurnIntent(
            civId = rome.civID, type = "alert.resolve", name = AlertType.CityConquered.name,
            value = city.id, names = arrayListOf("puppet")
        ))
        assertTrue(puppeted.reason, puppeted.accepted)
        val captured = puppeted.gameInfo.getCivilization(rome.civID).cities.first { it.id == city.id }
        assertTrue(captured.isPuppet)
        assertEquals(rome.civID, captured.civ.civID)
        assertTrue(puppeted.gameInfo.getCivilization(rome.civID).popupAlerts.none { it.type == AlertType.CityConquered })
        assertEquals(egypt.civID, city.civ.civID)
        assertTrue(attacked.gameInfo.getCivilization(rome.civID).popupAlerts.any { it.type == AlertType.CityConquered })
    }

    @Test
    fun alertChoicesExecuteOnTheAuthorityCopyAndStaleAlertsCanBeDismissed() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val rome = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val egypt = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        rome.playerId = "Rome"
        egypt.playerId = "Egypt"
        rome.diplomacy[egypt.civID] = DiplomacyManager(rome, egypt.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        egypt.diplomacy[rome.civID] = DiplomacyManager(egypt, rome.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        val egyptCity = fixture.addCity(egypt, fixture.getTile(2, 0))
        fixture.addCity(rome, fixture.getTile(-2, 0))
        egypt.popupAlerts.add(PopupAlert(AlertType.DeclarationOfFriendship, rome.civID))
        val accepted = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Egypt", TurnIntent(
            civId = egypt.civID, type = "alert.resolve", name = AlertType.DeclarationOfFriendship.name,
            value = rome.civID, names = arrayListOf("accept")
        ))
        assertTrue(accepted.reason, accepted.accepted)
        val egyptAfter = accepted.gameInfo.getCivilization(egypt.civID)
        assertTrue(egyptAfter.getDiplomacyManager(rome.civID)!!.hasFlag(
            com.unciv.logic.civilization.diplomacy.DiplomacyFlags.DeclarationOfFriendship))
        assertTrue(egyptAfter.popupAlerts.none { it.type == AlertType.DeclarationOfFriendship })
        assertFalse(egypt.getDiplomacyManager(rome.civID)!!.hasFlag(
            com.unciv.logic.civilization.diplomacy.DiplomacyFlags.DeclarationOfFriendship))
        assertTrue(egypt.popupAlerts.any { it.type == AlertType.DeclarationOfFriendship })

        val demandFixture = TestGame().apply { makeHexagonalMap(4) }
        val demander = demandFixture.addCiv(demandFixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        val promisee = demandFixture.addCiv(demandFixture.ruleset.nations.getValue("Egypt"), isPlayer = true)
        demander.playerId = "Rome"
        promisee.playerId = "Egypt"
        demander.diplomacy[promisee.civID] = DiplomacyManager(demander, promisee.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        promisee.diplomacy[demander.civID] = DiplomacyManager(promisee, demander.civID).apply { diplomaticStatus = DiplomaticStatus.Peace }
        demandFixture.addCity(demander, demandFixture.getTile(0, 0))
        demandFixture.addCity(promisee, demandFixture.getTile(2, 0))
        promisee.popupAlerts.add(PopupAlert(AlertType.DemandToNotAttackUs, demander.civID))
        val refused = AuthoritativeTurnExecutor.execute(demandFixture.gameInfo, "Egypt", TurnIntent(
            civId = promisee.civID, type = "alert.resolve", name = AlertType.DemandToNotAttackUs.name,
            value = demander.civID, names = arrayListOf("refuse")
        ))
        assertTrue(refused.reason, refused.accepted)
        assertTrue(refused.gameInfo.getCivilization(promisee.civID).isAtWarWith(
            refused.gameInfo.getCivilization(demander.civID)))
        assertTrue(promisee.popupAlerts.any { it.type == AlertType.DemandToNotAttackUs })
        assertFalse(promisee.isAtWarWith(demander))

        egypt.popupAlerts.add(PopupAlert(AlertType.Denounced, rome.civID))
        val stale = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Egypt", TurnIntent(
            civId = egypt.civID, type = "alert.resolve", name = AlertType.Denounced.name,
            value = rome.civID, names = arrayListOf("dismiss")
        ))
        assertTrue(stale.reason, stale.accepted)
        assertTrue(stale.gameInfo.getCivilization(egypt.civID).popupAlerts.none { it.type == AlertType.Denounced })
        val missing = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "Egypt", TurnIntent(
            civId = egypt.civID, type = "alert.resolve", name = AlertType.WonderBuilt.name,
            value = "Missing", names = arrayListOf("dismiss")
        ))
        assertFalse(missing.accepted)
        assertTrue(egyptCity.id.isNotEmpty())
    }


    @Test
    fun modUnitTriggerUniqueActionsExecuteOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        fixture.addCity(civ, fixture.getTile(0, 0))
        val uniqueText = "${UniqueType.OneTimeEnterGoldenAge.text} <for [1] movement>"
        val envoyType = fixture.createUnitType()
        val baseUnit = fixture.createBaseUnit(envoyType.name, uniqueText)
        baseUnit.movement = 2
        baseUnit.strength = 1
        val envoy = fixture.addUnit(baseUnit.name, civ, fixture.getTile(0, 0))

        val missingId = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = envoy.id, name = "TriggerUnique"
        ))
        assertFalse(missingId.accepted)
        val wrongId = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = envoy.id, name = "TriggerUnique",
            names = arrayListOf("Missing unique")
        ))
        assertFalse(wrongId.accepted)

        val triggered = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.action", unitId = envoy.id, name = "TriggerUnique",
            names = arrayListOf(uniqueText)
        ))
        assertTrue(triggered.reason, triggered.accepted)
        assertTrue(triggered.gameInfo.getCivilization(civ.civID).goldenAges.isGoldenAge())
        assertFalse(civ.goldenAges.isGoldenAge())
        assertTrue(triggered.gameInfo.getCivilization(civ.civID).units.getUnitById(envoy.id)!!.currentMovement < 2f)
        assertEquals(2f, envoy.currentMovement)
    }

    @Test
    fun dismissingPolicyAndSpyPromptsPersistsOnTheAuthorityCopy() {
        val fixture = TestGame().apply { makeHexagonalMap(4) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        fixture.addCity(civ, fixture.getTile(0, 0))
        civ.policies.shouldOpenPolicyPicker = true
        civ.espionageManager.dismissedShouldMoveSpies = false
        val policyDismissed = AuthoritativeTurnExecutor.execute(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "civ.dismissPolicyPicker"
        ))
        assertTrue(policyDismissed.reason, policyDismissed.accepted)
        assertFalse(policyDismissed.gameInfo.getCivilization(civ.civID).policies.shouldOpenPolicyPicker)
        assertTrue(civ.policies.shouldOpenPolicyPicker)
        val spiesDismissed = AuthoritativeTurnExecutor.execute(policyDismissed.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "civ.dismissMoveSpies"
        ))
        assertTrue(spiesDismissed.reason, spiesDismissed.accepted)
        assertTrue(spiesDismissed.gameInfo.getCivilization(civ.civID).espionageManager.dismissedShouldMoveSpies)
        assertFalse(civ.espionageManager.dismissedShouldMoveSpies)
    }


    @Test
    fun inPlaceExecutionUpdatesDeterministicClientStateAndRejectsWithoutLeakingState() {
        val fixture = TestGame().apply { makeHexagonalMap(3) }
        val civ = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true)
        civ.playerId = "player-a"
        val unit = fixture.addUnit("Warrior", civ, fixture.getTile(0, 0))
        val rejected = AuthoritativeTurnExecutor.executeInPlace(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.move", unitId = unit.id, x = 99, y = 99
        ))
        assertFalse(rejected.accepted)
        assertEquals(fixture.getTile(0, 0), unit.currentTile)
        assertEquals(null, unit.action)
        assertFalse(fixture.gameInfo.isExecutingAuthoritativeTurn)
        val accepted = AuthoritativeTurnExecutor.executeInPlace(fixture.gameInfo, "player-a", TurnIntent(
            civId = civ.civID, type = "unit.rename", unitId = unit.id, name = "InPlace"
        ))
        assertTrue(accepted.reason, accepted.accepted)
        assertEquals("InPlace", unit.instanceName)
        assertFalse(fixture.gameInfo.isExecutingAuthoritativeTurn)
    }

}
