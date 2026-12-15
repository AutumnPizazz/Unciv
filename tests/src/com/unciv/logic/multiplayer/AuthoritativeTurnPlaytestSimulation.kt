package com.unciv.logic.multiplayer

import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.utils.Base64Coder
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter
import com.unciv.UncivGame
import com.unciv.logic.civilization.PlayerType
import com.unciv.logic.files.UncivFiles
import com.unciv.logic.multiplayer.storage.AuthorityIntentRejectedException
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.models.metadata.Player
import com.unciv.testing.BaseTestRunner
import com.unciv.testing.TestGame
import com.unciv.view.GameView
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
        game.gameParameters.authoritativeTurnsVersion = 4
        game.gameParameters.players = ArrayList(players.map { Player(playerType = PlayerType.Human, playerId = it) })
        servers[0].uploadGame(game, withPreview = true, roomCode = roomCode(directory, url))
        val outboxes = players.indices.map { AuthoritativeTurnOutbox(FileHandle(File(directory, "clients/$it/intents"))) }
        var a = AuthoritativeTurnSession(game.gameId, players[0], servers[0], outboxes[0], servers[0].downloadGame(game.gameId))
        val b = AuthoritativeTurnSession(game.gameId, players[1], servers[1], outboxes[1], servers[1].downloadGame(game.gameId))
        var currentA = a.synchronize().gameInfo
        var currentB = b.synchronize().gameInfo
        currentA.authoritativeIntentSink = { a.submit(it); true }
        currentB.authoritativeIntentSink = { b.submit(it); true }
        val unit = GameView(currentA, currentA.getCivilization("Rome"))
            .getMapUnitView(currentA.getCivilization("Rome").units.getUnitById(units[0])!!)
        assertTrue(unit.trySetInstanceName("Vanguard"))
        assertTrue(unit.tryMoveToTile(GameView(currentA, currentA.getCivilization("Rome")).getTile(currentA.tileMap[0, 0])))
        assertEquals(null, currentA.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertEquals(-1, currentA.getCivilization("Rome").units.getUnitById(units[0])!!.currentTile.position.x)

        // A receipt response is lost, then the sending process restarts with its original journal.
        val received = servers[0].submitTurnIntent(game.gameId, outboxes[0].pending().first())
        assertEquals(1L, received.sequence)
        a = AuthoritativeTurnSession(game.gameId, players[0], servers[0], outboxes[0], servers[0].downloadGame(game.gameId))
        currentA = a.synchronize().gameInfo
        assertEquals("Vanguard", currentA.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertEquals(0, currentA.getCivilization("Rome").units.getUnitById(units[0])!!.currentTile.position.x)
        assertTrue(outboxes[0].pending().isEmpty())

        b.submit(TurnIntent(civId = "Egypt", type = "unit.move", unitId = units[1], x = 0))
        val conflict = b.synchronize()
        currentB = conflict.gameInfo
        assertTrue(conflict.failures.isNotEmpty())
        assertEquals("Vanguard", currentB.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertEquals(0, currentB.getCivilization("Rome").units.getUnitById(units[0])!!.currentTile.position.x)
        assertEquals(1, currentB.getCivilization("Egypt").units.getUnitById(units[1])!!.currentTile.position.x)
        currentA = a.synchronize().gameInfo
        assertEquals(1, currentA.getCivilization("Egypt").units.getUnitById(units[1])!!.currentTile.position.x)

        for ((i, name) in listOf("Rome", "Egypt").withIndex()) {
            val client = if (i == 0) a else b
            client.submit(TurnIntent(civId = name, type = "city.purchase", cityId = game.getCivilization(name).cities.single().id,
                name = "Warrior", names = arrayListOf("Gold")))
        }
        val concurrentA = async(Dispatchers.IO) { a.synchronize() }
        val concurrentB = async(Dispatchers.IO) { b.synchronize() }
        concurrentA.await()
        concurrentB.await()
        repeat(4) {
            currentA = a.synchronize().gameInfo
            currentB = b.synchronize().gameInfo
        }
        val ids = currentA.civilizations.flatMap { it.units.getCivUnits().map { unit -> unit.id }.toList() }
        assertEquals(4, ids.size)
        assertEquals(4, ids.distinct().size)
        assertEquals(ids.sorted(), currentB.civilizations.flatMap { it.units.getCivUnits().map { unit -> unit.id }.toList() }.sorted())

        a.submit(TurnIntent(civId = "Rome", type = "turn.ready"))
        b.submit(TurnIntent(civId = "Egypt", type = "turn.ready"))
        for (attempt in 0 until 200) {
            currentA = a.synchronize().gameInfo
            currentB = b.synchronize().gameInfo
            if (currentA.turns == 1 && currentB.turns == 1) break
            delay(25)
        }
        assertEquals(1, currentA.turns)
        assertEquals(1, currentB.turns)

        val lateError = try {
            servers[0].submitTurnIntent(game.gameId, TurnIntent(
                requestId = UUID.randomUUID().toString(), turn = 0, civId = "Rome", type = "unit.rename",
                unitId = units[0], name = "Late"
            ))
            null
        } catch (ex: AuthorityIntentRejectedException) {
            ex
        }
        assertNotNull("late request should be rejected", lateError)
        assertTrue(lateError!!.serverMessage.contains("different turn") || lateError.serverMessage.contains("其他回合"))

        a.submit(TurnIntent(turn = 1, civId = "Rome", type = "unit.rename", unitId = units[0], name = "Current"))
        currentA = a.synchronize().gameInfo
        currentB = b.synchronize().gameInfo
        assertEquals("Current", currentA.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertEquals("Current", currentB.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)

        val v3Request = HttpRequest.newBuilder(URI("$url/simultaneous-turn-authority/${game.gameId}?after=0&revision=-1"))
            .header("User-Agent", "UncivAuthorityPlaytest")
            .header("Authorization", "Basic ${Base64Coder.encodeString("${players[0]}:$password")}")
            .header("X-Unciv-Turn-Protocol", "3")
            .build()
        val v3Response = HttpClient.newHttpClient().send(v3Request, HttpResponse.BodyHandlers.ofString())
        assertEquals(426, v3Response.statusCode())
        assertTrue(v3Response.body().contains("更新客户端") || v3Response.body().contains("updated client"))

        val v3Game = servers[0].downloadGame(game.gameId).apply {
            gameParameters.authoritativeTurnsVersion = 3
        }
        val v3SaveBody = JsonValue(JsonValue.ValueType.`object`).apply {
            addChild("content", JsonValue(UncivFiles.gameInfoToString(v3Game, forceZip = true)))
            addChild("preview", JsonValue(UncivFiles.gameInfoToString(v3Game.asPreview())))
            addChild("lease", JsonValue(""))
            addChild("roomCode", JsonValue(""))
        }.toJson(JsonWriter.OutputType.json)
        val v3SaveRequest = HttpRequest.newBuilder(URI("$url/simultaneous-turn-saves/${game.gameId}"))
            .header("User-Agent", "UncivAuthorityPlaytest")
            .header("Authorization", "Basic ${Base64Coder.encodeString("${players[0]}:$password")}")
            .header("X-Unciv-Turn-Protocol", "2")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(v3SaveBody))
            .build()
        val v3SaveResponse = HttpClient.newHttpClient().send(v3SaveRequest, HttpResponse.BodyHandlers.ofString())
        assertEquals(426, v3SaveResponse.statusCode())
        assertTrue(v3SaveResponse.body().contains("更新客户端") || v3SaveResponse.body().contains("updated client"))

        val finalA = servers[0].downloadAuthorityState(game.gameId)
        val finalB = servers[1].downloadAuthorityState(game.gameId)
        assertEquals(finalA.revision, finalB.revision)
        assertEquals(finalA.content, finalB.content)
        assertEquals(1, finalA.turn)
        val unchanged = servers[0].downloadAuthorityState(game.gameId, finalA.latestSequence, finalA.revision)
        assertTrue(unchanged.content.isEmpty())
        assertEquals(finalA.revision, unchanged.revision)
        val finalGame = UncivFiles.gameInfoFromString(finalA.content)
        assertEquals(1, finalGame.turns)
        for (entry in finalA.intents) {
            val applied = AuthoritativeTurnExecutor.executeInPlace(finalGame, entry.playerId, entry.intent)
            check(applied.accepted) { "final intent ${entry.sequence} rejected: ${applied.reason}" }
        }
        assertEquals("Current", finalGame.getCivilization("Rome").units.getUnitById(units[0])!!.instanceName)
        assertTrue(outboxes.all { it.pending().isEmpty() })
        val restarted = AuthoritativeTurnSession(game.gameId, players[0], servers[0], outboxes[0],
            servers[0].downloadGame(game.gameId)).synchronize()
        assertTrue(restarted.failures.isEmpty())
        assertEquals(finalA.revision, restarted.revision)
        File(directory, "logs/authority-report.md").writeText("""
            # 权威意图流双会话原型

            验证命令：`./playtest-sim/run.sh authority`。

            - 本地真实 Go HTTP + 两个独立确定性会话按服务端顺序应用意图流。
            - 通过改名后移动、目标冲突拒绝、并发购兵身份唯一、丢失接收响应后重启、幂等重试、回合边界结算、跨回合迟到拒绝。
            - 请求共 ${finalA.latestSequence} 条；双方日志清空，检查点仅在回合边界更新。
            - 最终修订号 ${finalA.revision}，已分配序号 ${finalA.latestSequence}；两会话读取的完整检查点逐字一致。
            - 旧 v3 权威请求与建房/存档请求均返回 426 更新提醒。
            - 未覆盖实际界面、独立桌面或 Android 进程、后台恢复及生产服务。
        """.trimIndent())
        File(directory, "clients/final.json").writeText(UncivFiles.gameInfoToString(finalGame))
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
