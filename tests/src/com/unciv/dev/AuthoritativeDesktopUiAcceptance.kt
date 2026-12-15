package com.unciv.dev

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.headless.HeadlessFiles
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Graphics
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.utils.Base64Coder
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter
import com.unciv.UncivGame
import com.unciv.logic.GameInfo
import com.unciv.logic.civilization.AlertType
import com.unciv.logic.civilization.PlayerType
import com.unciv.logic.civilization.PopupAlert
import com.unciv.logic.multiplayer.Multiplayer
import com.unciv.logic.multiplayer.TurnIntent
import com.unciv.logic.multiplayer.storage.MultiplayerServer
import com.unciv.models.metadata.GameSettings
import com.unciv.models.metadata.Player
import com.unciv.testing.TestGame
import com.unciv.ui.components.extensions.isEnabled
import com.unciv.ui.components.fonts.Fonts
import com.unciv.ui.screens.LanguagePickerScreen
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.ui.screens.mainmenuscreen.MainMenuScreen
import com.unciv.ui.screens.worldscreen.AlertPopup
import com.unciv.ui.screens.worldscreen.WorldScreen
import com.unciv.ui.screens.worldscreen.worldmap.WorldMapHolder
import com.unciv.utils.Concurrency
import com.unciv.utils.Display
import com.unciv.utils.PlatformDisplay
import com.unciv.view.GameView
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.CookieManager
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Properties
import java.util.UUID
import kotlin.system.exitProcess

/**
 * Real desktop window acceptance for the authoritative turn flow.
 *
 * Run via `./playtest-sim/run.sh ui` (requires the private Go server, a display or Xvfb).
 * The harness creates a two-player authoritative game on the real service, opens the real
 * LWJGL WorldScreen, resolves a real AlertPopup by clicking its button, moves a unit with the
 * real single-tap map click path, and clicks the real NextTurn button while the second player
 * readies through a background session. Every step waits for a published checkpoint.
 */
object AuthoritativeDesktopUiAcceptance {
    private const val WIDTH = 1280
    private const val HEIGHT = 800

    @JvmStatic
    fun main(args: Array<String>) {
        System.setProperty("java.awt.headless", "true")
        val configured = System.getProperty("playtest.sim.dir")
            ?: error("Run playtest-sim/run.sh ui (playtest.sim.dir is not set)")
        val directory = File(configured)
        val properties = Properties().apply { File(directory, "config.properties").reader().use { load(it) } }
        check(properties.getProperty("authority") == "true") { "ui mode requires the authority server" }
        val url = properties.getProperty("server")
        check(URI(url).host == "127.0.0.1")

        Gdx.files = HeadlessFiles()
        val players = listOf(UUID.randomUUID().toString(), UUID.randomUUID().toString())
        val password = UUID.randomUUID().toString()
        val servers = players.map { id ->
            MultiplayerServer.forTesting(url, mapOf("Authorization" to "Basic ${Base64Coder.encodeString("$id:$password")}"))
        }
        for ((i, server) in servers.withIndex()) check(server.fileStorage().authenticate(players[i], password))

        val fixture = TestGame().apply { makeHexagonalMap(6) }
        UncivGame.Current.settings.tutorialTasksCompleted.addAll(listOf("Meet another civilization", "Move unit"))
        val rome = fixture.addCiv(fixture.ruleset.nations.getValue("Rome"), isPlayer = true).apply { playerId = players[0] }
        val egypt = fixture.addCiv(fixture.ruleset.nations.getValue("Egypt"), isPlayer = true).apply { playerId = players[1] }
        fixture.addCity(rome, fixture.getTile(-4, 0)).cityConstructions.addToQueue("Warrior")
        fixture.addCity(egypt, fixture.getTile(4, 0)).cityConstructions.addToQueue("Warrior")
        val warrior = fixture.addUnit("Warrior", rome, fixture.getTile(-3, 0))
        fixture.addUnit("Warrior", egypt, fixture.getTile(3, 0))
        rome.tech.techsToResearch.add("Pottery")
        egypt.tech.techsToResearch.add("Pottery")
        for (tile in fixture.tileMap.values) {
            tile.setExplored(rome, true)
            tile.setExplored(egypt, true)
        }
        rome.cache.updateViewableTiles()
        egypt.cache.updateViewableTiles()
        rome.popupAlerts.clear()
        egypt.popupAlerts.clear()
        rome.popupAlerts.add(PopupAlert(AlertType.GoldenAge, ""))
        val game = fixture.gameInfo
        game.currentPlayer = "Rome"
        game.currentPlayerCiv = rome
        game.gameParameters.isOnlineMultiplayer = true
        game.gameParameters.simultaneousTurns = true
        game.gameParameters.authoritativeTurnsVersion = 4
        game.gameParameters.players = ArrayList(players.map { Player(playerType = PlayerType.Human, playerId = it) })
        runBlocking { servers[0].uploadGame(game, withPreview = true, roomCode = roomCode(directory, url)) }
        val snapshot = runBlocking { servers[0].downloadGame(game.gameId) }
        val targetPosition = fixture.getTile(-2, 0).position
        val dataDir = File(directory, "clients/ui").absolutePath

        Display.platform = object : PlatformDisplay {}
        val config = Lwjgl3ApplicationConfiguration().apply {
            setTitle("Unciv - authoritative UI acceptance")
            setWindowedMode(WIDTH, HEIGHT)
            setForegroundFPS(60)
            setPauseWhenLostFocus(false)
            setAutoIconify(false)
            setIdleFPS(60)
        }
        Lwjgl3Application(
            UiRun(dataDir, directory, servers, players, game.gameId, snapshot, warrior.id, targetPosition),
            config
        )
    }

    private class UiRun(
        private val dataDir: String,
        private val directory: File,
        private val servers: List<MultiplayerServer>,
        private val players: List<String>,
        private val gameId: String,
        private val snapshot: GameInfo,
        private val warriorId: Int,
        private val targetPosition: com.unciv.logic.map.HexCoord
    ) : UncivGame(false) {
        private var stage = 0
        private var stageStarted = 0L
        private var frames = 0
        private var screenBeforeAction: WorldScreen? = null
        private var initialRevision = -1L
        private var initialSequence = -1L
        private var movedScreen: WorldScreen? = null
        private var turnToAdvance = -1

        init {
            customDataDirectory = dataDir
        }

        override fun create() {
            Fonts.fontImplementation = FontDesktop()
            super.create()
            Gdx.graphics.setContinuousRendering(true)
            (Gdx.graphics as Lwjgl3Graphics).window.focusWindow()
        }

        override fun render() {
            val now = System.nanoTime()
            if (stageStarted == 0L) stageStarted = now
            super.render()
            frames++
            try {
                advance(now)
            } catch (t: Throwable) {
                t.printStackTrace()
                System.out.flush()
                exitProcess(1)
            }
        }

        private fun enter(next: Int) {
            stage = next
            stageStarted = System.nanoTime()
        }

        private fun timedOut(now: Long, seconds: Long = 30): Boolean =
            now - stageStarted > seconds * 1_000_000_000L

        private fun fail(message: String): Nothing {
            System.err.println("UI_ACCEPTANCE_FAIL: $message (stage=$stage frames=$frames)")
            System.err.flush()
            System.out.flush()
            exitProcess(1)
        }

        private fun findWorld(): WorldScreen? = screen as? WorldScreen

        private fun waitWorldSync(now: Long) {
            if (timedOut(now)) fail("timed out waiting for an authoritative WorldScreen")
        }

        private fun advance(now: Long) {
            when (stage) {
                0 -> {
                    if (screen is LanguagePickerScreen) {
                        settings.language = "English"
                        settings.updateLocaleFromLanguage()
                        settings.isFreshlyCreated = false
                        goToMainMenu()
                        return
                    }
                    if (screen !is MainMenuScreen) {
                        if (timedOut(now)) fail("MainMenuScreen not reached")
                        return
                    }
                    settings.showTutorials = false
                    settings.checkForDueUnits = false
                    settings.singleTapMove = true
                    settings.automatedUnitsMoveOnTurnStart = false
                    settings.multiplayer.setUserId(players[0])
                    try { onlineMultiplayer.multiplayerGameUpdater.cancel() } catch (_: Throwable) {}
                    onlineMultiplayer = Multiplayer(servers[0])
                    Concurrency.run("UI acceptance load") { loadGame(snapshot, skipPlayerReadyScreen = true) }
                    enter(1)
                }
                1 -> {
                    val ws = findWorld() ?: run { waitWorldSync(now); return }
                    if (!ws.canSubmitAuthoritativeIntent) {
                        if (timedOut(now)) fail("WorldScreen did not become ready for authority intents")
                        return
                    }
                    initialRevision = ws.gameInfo.authoritativeRevision
                    initialSequence = ws.gameInfo.authoritativeSequence
                    screenBeforeAction = ws
                    enter(2)
                }
                2 -> {
                    val ws = findWorld() ?: run { waitWorldSync(now); return }
                    val popup = ws.stage.actors.firstOrNull { it is AlertPopup && it.isVisible } as? AlertPopup
                    if (popup == null) {
                        if (timedOut(now)) fail("Golden Age alert popup was not shown")
                        return
                    }
                    val button = allActors(popup).filterIsInstance<TextButton>()
                        .firstOrNull { it.isVisible && !it.isDisabled }
                        ?: fail("Alert popup had no enabled button")
                    clickActor(ws.stage, button)
                    screenBeforeAction = ws
                    enter(3)
                }
                3 -> {
                    val ws = findWorld() ?: run { waitWorldSync(now); return }
                    val romeCiv = ws.gameInfo.getCivilization("Rome")
                    if (romeCiv.popupAlerts.any { it.type == AlertType.GoldenAge } ||
                        !ws.canSubmitAuthoritativeIntent) {
                        if (timedOut(now)) fail("Alert popup did not resolve through the ordered intent stream")
                        return
                    }
                    if (ws.gameInfo.authoritativeSequence <= initialSequence)
                        fail("Alert resolution did not advance the intent sequence")
                    if (ws.gameInfo.authoritativeRevision != initialRevision)
                        fail("Ordinary intent changed the checkpoint revision")
                    val view = GameView(ws.gameInfo, romeCiv)
                    val unit = romeCiv.units.getUnitById(warriorId)
                        ?: fail("Roma warrior missing from checkpoint")
                    val unitTile = view.getTile(unit.currentTile)
                    ws.mapHolder.onTileClicked(unitTile)
                    movedScreen = ws
                    enter(4)
                }
                4 -> {
                    // One rendered frame lets UnitTable select the clicked unit before the target click.
                    val ws = findWorld() ?: run { waitWorldSync(now); return }
                    if (ws !== movedScreen) {
                        if (timedOut(now)) fail("WorldScreen changed while selecting the unit")
                        return
                    }
                    val view = GameView(ws.gameInfo, ws.gameInfo.getCivilization("Rome"))
                    val targetTile = view.getTile(ws.gameInfo.tileMap[targetPosition])
                    ws.mapHolder.onTileClicked(targetTile)
                    enter(5)
                }
                5 -> {
                    val ws = findWorld() ?: run { waitWorldSync(now); return }
                    val unit = ws.gameInfo.getCivilization("Rome").units.getUnitById(warriorId)
                    if (ws !== movedScreen || unit?.currentTile?.position != targetPosition ||
                        !ws.canSubmitAuthoritativeIntent) {
                        if (timedOut(now)) fail("Single-tap move did not reach the target through the ordered intent stream")
                        return
                    }
                    if (ws.gameInfo.authoritativeRevision != initialRevision)
                        fail("Ordinary unit move reloaded the turn checkpoint")
                    screenBeforeAction = ws
                    val button = findNextTurnButton(ws.stage) ?: fail("NextTurnButton not found")
                    if (button.isDisabled) {
                        if (timedOut(now)) fail("NextTurnButton stayed disabled")
                        return
                    }
                    turnToAdvance = ws.gameInfo.turns
                    runBlocking {
                        servers[1].submitTurnIntent(gameId, TurnIntent(
                            requestId = UUID.randomUUID().toString(),
                            turn = turnToAdvance, civId = "Egypt", type = "turn.ready"
                        ))
                    }
                    clickActor(ws.stage, button)
                    enter(6)
                }
                6 -> {
                    val ws = findWorld() ?: run { waitWorldSync(now); return }
                    if (ws.gameInfo.turns <= turnToAdvance || !ws.canSubmitAuthoritativeIntent) {
                        if (timedOut(now)) fail("NextTurn button did not advance the turn through the server")
                        return
                    }
                    val unit = ws.gameInfo.getCivilization("Rome").units.getUnitById(warriorId)
                    val summary = """
                        # 桌面真实界面验收

                        验证命令：`./playtest-sim/run.sh ui`。

                        - 真实 LWJGL 窗口与 WorldScreen 连接本地真实 Go 权威服务，渲染 $frames 帧。
                        - 通过 Stage 点击关闭真实 AlertPopup 并由有序意图流增量应用。
                        - 通过地图点击选中并单步移动单位：单位到达 $targetPosition，意图序号推进至 ${ws.gameInfo.authoritativeSequence}，普通操作未重载检查点。
                        - 通过真实 NextTurnButton 与第二名玩家就绪请求推进回合：${turnToAdvance} -> ${ws.gameInfo.turns}。
                        - 单位仍在目标地块：$unit。
                        - 未覆盖 Android 真机或生产服务。
                    """.trimIndent()
                    File(directory, "logs/ui-report.md").writeText(summary + "\n")
                    println(summary)
                    System.out.flush()
                    exitProcess(0)
                }
            }
        }

        private fun allActors(actor: Actor): Sequence<Actor> = sequence {
            yield(actor)
            if (actor is Group) for (child in actor.children) yieldAll(allActors(child))
        }

        private fun findNextTurnButton(stage: Stage): com.unciv.ui.screens.worldscreen.status.NextTurnButton? =
            allActors(stage.root).filterIsInstance<com.unciv.ui.screens.worldscreen.status.NextTurnButton>().firstOrNull()

        private fun clickActor(stage: Stage, actor: Actor) {
            val center = actor.localToStageCoordinates(Vector2(actor.width / 2f, actor.height / 2f))
            val screenPoint = stage.stageToScreenCoordinates(center)
            val x = screenPoint.x.toInt()
            val y = screenPoint.y.toInt()
            stage.mouseMoved(x, y)
            stage.touchDown(x, y, 0, 0)
            stage.touchUp(x, y, 0, 0)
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
        check(client.send(login, HttpResponse.BodyHandlers.discarding()).statusCode() == 200)
        val request = HttpRequest.newBuilder(URI("$url/api/simultaneous-turn-room-codes"))
            .POST(HttpRequest.BodyPublishers.noBody()).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 201) { "room code request failed: ${response.statusCode()} ${response.body()}" }
        return JsonReader().parse(response.body()).getString("code")
    }
}
