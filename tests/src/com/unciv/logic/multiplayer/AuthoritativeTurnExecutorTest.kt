package com.unciv.logic.multiplayer

import com.unciv.Constants
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.logic.civilization.diplomacy.DiplomacyManager
import com.unciv.logic.civilization.diplomacy.DiplomaticStatus
import com.unciv.json.json
import com.unciv.logic.GameInfo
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
    fun readinessAdvancesExactlyOnceAndRejectsLateRequestsFromThePreviousTurn() {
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
        val second = AuthoritativeTurnExecutor.execute(first.gameInfo, "Egypt", TurnIntent(civId = "Egypt", type = "turn.ready"))
        assertTrue(second.accepted)
        assertEquals(1, second.gameInfo.turns)
        val duplicate = AuthoritativeTurnExecutor.execute(second.gameInfo, "Egypt", TurnIntent(civId = "Egypt", type = "turn.ready"))
        assertEquals(false, duplicate.accepted)
        assertEquals(1, duplicate.gameInfo.turns)
        assertEquals(0, fixture.gameInfo.turns)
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
}
