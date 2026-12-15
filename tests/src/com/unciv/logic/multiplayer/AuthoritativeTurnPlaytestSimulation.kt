package com.unciv.logic.multiplayer

import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.utils.Base64Coder
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter
import com.unciv.UncivGame
import com.unciv.logic.civilization.PlayerType
import com.unciv.logic.files.UncivFiles
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.models.metadata.Player
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.view.GameView
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.CookieManager
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Properties
import java.util.UUID

/** Optional real-Go prototype, not a desktop/Android UI acceptance test. */
@RunWith(BaseTestRunner::class)
class AuthoritativeTurnPlaytestSimulation {
    @Test
    fun twoSessionsConvergeAfterConcurrentRequestsRejectionRestartAndAuthorityTakeover() = runBlocking {
        val configured = System.getProperty("playtest.sim.dir")
        assumeTrue("Run playtest-sim/run.sh authority with an authorized private server copy", configured != null)
        val directory = File(configured!!)
        val properties = Properties().apply { File(directory, "config.properties").reader().use { load(it) } }
        assumeTrue(properties.getProperty("authority") == "true")
        val url = properties.getProperty("server")
        check(URI(url).host == "127.0.0.1")
        val players = listOf(UUID.randomUUID().toString(), UUID.randomUUID().toString())
        val password = UUID.randomUUID().toString()
        val servers = players.map { id ->
            MultiplayerServer.forTesting(url, mapOf("Authorization" to "Basic ${Base64Coder.encodeString("$id:$password")}"))
        }
        for ((i, server) in servers.withIndex()) assertTrue(server.fileStorage().authenticate(players[i], password))
        val fixture = TestGame().apply { makeHexagonalMap(6) }
        UncivGame.Current.settings.tutorialTasksCompleted.add("Meet another civilization")
        val units = ArrayList<Int>()
        for ((i, name) in listOf("Rome", "Egypt").withIndex()) {
            val civ = fixture.addCiv(fixture.ruleset.nations.getValue(name), isPlayer = true)
            civ.playerId = players[i]
            fixture.addCity(civ, fixture.getTile(if (i == 0) -4 else 4, 0))
            units.add(fixture.addUnit("Warrior", civ, fixture.getTile(if (i == 0) -1 else 1, 0)).id)
            civ.addGold(1000)
            civ.tech.techsToResearch.add("Pottery")
        }
        val game = fixture.gameInfo
        game.currentPlayer = "Rome"
        game.currentPlayerCiv = game.getCivilization("Rome")
        game.gameParameters.isOnlineMultiplayer = true
        game.gameParameters.simultaneousTurns = true
        game.gameParameters.authoritativeTurnsVersion = 3
        game.gameParameters.players = ArrayList(players.map { Player(playerType = PlayerType.Human, playerId = it) })
        servers[0].uploadGame(game, withPreview = true, roomCode = roomCode(directory, url))
        val outboxes = players.indices.map { AuthoritativeTurnOutbox(FileHandle(File(directory, "clients/$it/intents"))) }
        fun session(i: Int) = AuthoritativeTurnSession(game.gameId, players[i], servers[i], outboxes[i])
        var a = session(0)
        val b = session(1)
        val snapshotA = a.synchronize().gameInfo
        val snapshotB = b.synchronize().gameInfo
        snapshotA.authoritativeIntentSink = { a.submit(it); true }
        val unit = GameView(snapshotA, snapshotA.getCivilization("Rome")).getMapUnitView(snapshotA.getCivilization("Rome").units.getUnitById(units[0])!!)
        assertTrue(unit.trySetInstanceName("Vanguard"))
        assertTrue(unit.tryMoveToTile(GameView(snapshotA, snapshotA.getCivilization("Rome")).getTile(snapshotA.tileMap[0, 0])))
        assertEquals(null, snapshotA.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertEquals(-1, snapshotA.getCivilization("Rome").units.getUnitById(units[0])!!.currentTile.position.x)
        // A receipt response is lost, then the sending process restarts with its original journal.
        val received = servers[0].submitTurnIntent(game.gameId, outboxes[0].pending().first())
        assertEquals(1L, received.sequence)
        a = session(0)
        b.submit(TurnIntent(civId = "Egypt", type = "unit.move", unitId = units[1], x = 0))
        a.synchronize()
        b.synchronize()
        a.synchronize()
        val conflict = b.synchronize()
        assertTrue(conflict.outcomes.any { !it.accepted })
        assertEquals("Vanguard", conflict.gameInfo.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertEquals(0, conflict.gameInfo.getCivilization("Rome").units.getUnitById(units[0])!!.currentTile.position.x)
        assertEquals(1, snapshotB.getCivilization("Egypt").units.getUnitById(units[1])!!.currentTile.position.x)

        for ((i, name) in listOf("Rome", "Egypt").withIndex()) {
            val client = if (i == 0) a else b
            client.submit(TurnIntent(civId = name, type = "city.purchase", cityId = game.getCivilization(name).cities.single().id,
                name = "Warrior", names = arrayListOf("Gold")))
        }
        val concurrentA = async(Dispatchers.IO) { a.synchronize() }
        val concurrentB = async(Dispatchers.IO) { b.synchronize() }
        concurrentA.await()
        concurrentB.await()
        val purchased = a.synchronize().gameInfo
        val ids = purchased.civilizations.flatMap { it.units.getCivUnits().map { unit -> unit.id }.toList() }
        assertEquals(4, ids.size)
        assertEquals(4, ids.distinct().size)
        a.releaseLease()
        b.releaseLease()

        val abandoned = a.submit(TurnIntent(civId = "Rome", type = "unit.rename", unitId = units[0], name = "After takeover"))
        servers[0].submitTurnIntent(game.gameId, abandoned)
        val token = servers[0].acquireAuthorityLease(game.gameId)!!
        // Execution without publication must never become visible, and must be safe to repeat.
        val abandonedExecution = AuthoritativeTurnExecutor.execute(purchased, players[0], abandoned)
        assertTrue(abandonedExecution.accepted)
        assertEquals("Vanguard", servers[1].downloadGame(game.gameId).getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        servers[0].releaseAuthorityLease(game.gameId, token)
        val takenOver = b.synchronize()
        assertEquals("After takeover", takenOver.gameInfo.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        a.synchronize()
        assertTrue(outboxes[0].pending().isEmpty())

        a.submit(TurnIntent(civId = "Rome", type = "unit.rename", unitId = -999, name = "Invalid"))
        // A malformed argument can reach the engine despite transport-level validation.
        val malformed = HttpRequest.newBuilder(URI("$url/simultaneous-turn-authority/${game.gameId}/intents"))
            .header("User-Agent", "UncivAuthorityPlaytest")
            .header("Authorization", "Basic ${Base64Coder.encodeString("${players[0]}:$password")}")
            .header("X-Unciv-Turn-Protocol", "3")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                """{"requestId":"${UUID.randomUUID()}","turn":0,"civId":"Rome","type":"unit.rename","unitId":${units[0]},"name":null}"""))
            .build()
        assertEquals(200, HttpClient.newHttpClient().send(malformed, HttpResponse.BodyHandlers.discarding()).statusCode())
        a.submit(TurnIntent(civId = "Rome", type = "turn.ready"))
        a.synchronize()
        b.submit(TurnIntent(civId = "Egypt", type = "turn.ready"))
        b.synchronize()
        a.submit(TurnIntent(turn = 0, civId = "Rome", type = "unit.rename", unitId = units[0], name = "Late"))
        a.submit(TurnIntent(turn = 1, civId = "Rome", type = "unit.rename", unitId = units[0], name = "Current"))
        a.synchronize()
        b.synchronize()
        a.synchronize()
        val finalA = servers[0].downloadAuthorityState(game.gameId)
        val finalB = servers[1].downloadAuthorityState(game.gameId)
        assertEquals(finalA.revision, finalB.revision)
        assertEquals(finalA.content, finalB.content)
        val unchanged = servers[0].downloadAuthorityState(game.gameId, finalA.processedSequence, finalA.revision)
        assertTrue(unchanged.content.isEmpty())
        assertEquals(finalA.revision, unchanged.revision)
        val finalGame = UncivFiles.gameInfoFromString(finalA.content)
        assertEquals(1, finalGame.turns)
        assertEquals("Current", finalGame.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertEquals(12L, finalA.processedSequence)
        assertEquals(4, finalA.outcomes.count { !it.accepted })
        assertTrue(finalA.outcomes.any { it.reason == "The action failed during execution" })
        assertTrue(outboxes.all { it.pending().isEmpty() })
        val replaced = session(0).synchronize()
        assertTrue(replaced.outcomes.isEmpty())
        assertEquals(finalA.revision, replaced.revision)
        File(directory, "logs/authority-report.md").writeText("""
            # 权威执行双会话原型

            验证命令：`./playtest-sim/run.sh authority`。

            - 本地真实 Go HTTP + 两份独立 Kotlin 检查点与持久化日志。
            - 通过改名后移动、目标冲突拒绝、并发购兵身份唯一、丢失接收响应后重启、未发布执行接管、无效或执行异常请求后继续、跨回合迟到拒绝。
            - 请求共 12 条，明确拒绝 4 条；双方日志清空，重建会话不重复返回历史拒绝结果。
            - 最终修订号 ${finalA.revision}，进度 ${finalA.processedSequence}；两会话读取的完整检查点逐字一致。
            - 未覆盖实际界面、独立桌面或 Android 进程、后台恢复及生产服务。
        """.trimIndent())
        File(directory, "clients/final.json").writeText(finalA.content)
        a.releaseLease()
        b.releaseLease()
    }

    private fun roomCode(directory: File, url: String): String {
        val client = HttpClient.newBuilder().cookieHandler(CookieManager()).build()
        val password = File(directory, "server/admin-password").readText().trim()
        val body = JsonValue(JsonValue.ValueType.`object`).apply {
            addChild("username", JsonValue("admin"))
            addChild("password", JsonValue(password))
        }.toJson(JsonWriter.OutputType.json)
        val login = HttpRequest.newBuilder(URI("$url/api/login")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        assertEquals(200, client.send(login, HttpResponse.BodyHandlers.discarding()).statusCode())
        val request = HttpRequest.newBuilder(URI("$url/api/simultaneous-turn-room-codes"))
            .POST(HttpRequest.BodyPublishers.noBody()).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(201, response.statusCode())
        return JsonReader().parse(response.body()).getString("code")
    }
}
