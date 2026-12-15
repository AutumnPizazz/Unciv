package com.unciv.logic.multiplayer

import com.badlogic.gdx.files.FileHandle
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.view.GameView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import com.unciv.UncivGame
import com.unciv.logic.UncivShowableException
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
        assertFalse(cityView.trySetRazing(true))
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
}
