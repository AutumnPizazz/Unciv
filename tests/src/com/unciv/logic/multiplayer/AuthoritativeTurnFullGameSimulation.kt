package com.unciv.logic.multiplayer

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.utils.Base64Coder
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter
import com.unciv.Constants
import com.unciv.UncivGame
import com.unciv.logic.GameInfo
import com.unciv.logic.GameStarter
import com.unciv.logic.civilization.PlayerType
import com.unciv.logic.files.UncivFiles
import com.unciv.logic.map.MapParameters
import com.unciv.logic.map.MapSize
import com.unciv.logic.map.MapType
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.models.metadata.GameParameters
import com.unciv.models.metadata.GameSettings
import com.unciv.models.metadata.GameSetupInfo
import com.unciv.models.metadata.Player
import com.unciv.models.ruleset.RulesetCache
import com.unciv.testing.BaseTestRunner
import kotlinx.coroutines.delay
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

/** Optional real-Go full-game simulation from game creation to timeout victory. */
@RunWith(BaseTestRunner::class)
class AuthoritativeTurnFullGameSimulation {
    @Test
    fun smallGameReachesTimeoutVictoryThroughTwoAuthoritativeSessions() = runBlocking {
        val configured = System.getProperty("playtest.sim.dir")
        assumeTrue("Run playtest-sim/run.sh fullgame with an authorized private server copy", configured != null)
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

        UncivGame.Current = UncivGame()
        RulesetCache.loadRulesets(noMods = true)
        val files = UncivFiles(Gdx.files)
        val settingsBackup = files.getGeneralSettings()
        val settings = GameSettings().apply {
            musicVolume = 0f
            soundEffectsVolume = 0f
            citySoundsVolume = 0f
            voicesVolume = 0f
        }
        UncivGame.Current.files = files
        UncivGame.Current.settings = settings
        val mapParameters = MapParameters().apply {
            mapSize = MapSize.Small
            type = MapType.pangaea
            shape = com.unciv.logic.map.MapShape.hexagonal
            seed = 42L
        }
        val parameters = GameParameters().apply {
            difficulty = "Prince"
            speed = "Quick"
            isOnlineMultiplayer = true
            simultaneousTurns = true
            authoritativeTurnsVersion = 3
            maxTurns = 3
            victoryTypes = arrayListOf("Time")
            noBarbarians = true
            randomNumberOfCityStates = false
            numberOfCityStates = 2
            randomNumberOfPlayers = false
            this.players = arrayListOf(
                Player("Rome", PlayerType.Human, players[0]),
                Player("Egypt", PlayerType.Human, players[1]),
                Player(Constants.random, PlayerType.AI, "")
            )
        }
        try {
            val game = GameStarter.startNewGame(GameSetupInfo(parameters, mapParameters))
            assertEquals(2, game.civilizations.count { it.isHuman() && it.isAlive() })
            servers[0].uploadGame(game, withPreview = true, roomCode = roomCode(directory, url))
            val outboxes = players.indices.map { AuthoritativeTurnOutbox(FileHandle(File(directory, "clients/$it/intents"))) }
            fun session(i: Int) = AuthoritativeTurnSession(game.gameId, players[i], servers[i], outboxes[i])
            val a = session(0)
            val b = session(1)
            val initialA = a.synchronize()
            val initialB = b.synchronize()
            assertEquals(initialA.revision, initialB.revision)
            var finalGame: GameInfo? = null
            val observedTurns = ArrayList<Int>()
            for (round in 0 until 10) {
                val turn = (servers[0].downloadAuthorityState(game.gameId).let { UncivFiles.gameInfoFromString(it.content) }).turns
                val beforeRevision = servers[0].downloadAuthorityState(game.gameId).revision
                a.submit(TurnIntent(turn = turn, civId = "Rome", type = "turn.ready"))
                b.submit(TurnIntent(turn = turn, civId = "Egypt", type = "turn.ready"))
                var next: GameInfo? = null
                for (attempt in 0 until 200) {
                    a.synchronize()
                    b.synchronize()
                    val state = servers[0].downloadAuthorityState(game.gameId)
                    if (state.revision > beforeRevision && state.pending.isEmpty()) {
                        val parsed = UncivFiles.gameInfoFromString(state.content)
                        if (parsed.turns > turn || parsed.victoryData != null) {
                            next = parsed
                            break
                        }
                    }
                    delay(25)
                }
                assertNotNull("turn $turn did not settle", next)
                observedTurns.add(next!!.turns)
                if (next.victoryData != null) {
                    finalGame = next
                    break
                }
            }
            val finished = requireNotNull(finalGame) { "game did not reach victory within the round limit: $observedTurns" }
            assertEquals("Time", finished.victoryData!!.victoryType)
            assertEquals(parameters.maxTurns + 1, finished.turns)
            assertTrue(finished.civilizations.any { it.cities.isNotEmpty() })
            assertTrue(observedTurns.size >= 2)
            val finalA = servers[0].downloadAuthorityState(game.gameId)
            val finalB = servers[1].downloadAuthorityState(game.gameId)
            assertEquals(finalA.revision, finalB.revision)
            assertEquals(finalA.content, finalB.content)
            assertEquals(finalA.processedSequence, finalB.processedSequence)
            assertTrue(finalA.pending.isEmpty())
            assertTrue(outboxes.all { it.pending().isEmpty() })
            val unchanged = servers[0].downloadAuthorityState(game.gameId, finalA.processedSequence, finalA.revision)
            assertTrue(unchanged.content.isEmpty())
            File(directory, "clients/fullgame-final.json").writeText(finalA.content)
            File(directory, "logs/fullgame-report.md").writeText("""
                # 权威执行完整对局模拟

                验证命令：`./playtest-sim/run.sh fullgame`。

                - 由 GameStarter 生成小型地图对局，两名真人玩家经两个独立权威会话提交回合就绪，AI 回合由权威副本处理。
                - 经过 ${observedTurns.size} 个回合推进，于第 ${finished.turns} 回合触发 Time 胜利（第 ${finished.victoryData!!.victoryTurn} 回合结算）。
                - 最终修订号 ${finalA.revision}，处理进度 ${finalA.processedSequence}；双方存档逐字一致，待处理队列与本地待确认日志为空。
                - 已知修订号读取省略检查点正文。
                - 未覆盖桌面或 Android 真实界面与生产服务。
            """.trimIndent())
            a.releaseLease()
            b.releaseLease()
        } finally {
            settingsBackup.save()
            UncivGame.Current.settings = settingsBackup
        }
    }

    private fun roomCode(directory: File, url: String): String {
        val client = HttpClient.newBuilder().cookieHandler(CookieManager()).build()
        val adminPassword = File(directory, "server/admin-password").readText().trim()
        val body = JsonValue(JsonValue.ValueType.`object`).apply {
            addChild("username", JsonValue("admin"))
            addChild("password", JsonValue(adminPassword))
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
