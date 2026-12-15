package com.unciv.dev

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.headless.HeadlessFiles
import com.unciv.UncivGame
import com.unciv.logic.GameInfo
import com.unciv.logic.GameStarter
import com.unciv.logic.civilization.PlayerType
import com.unciv.logic.files.UncivFiles
import com.unciv.logic.map.MapParameters
import com.unciv.logic.map.MapSize
import com.unciv.logic.map.MapType
import com.unciv.logic.multiplayer.AuthoritativeTurnExecutor
import com.unciv.logic.multiplayer.TurnIntent
import com.unciv.models.metadata.BaseRuleset
import com.unciv.models.metadata.GameParameters
import com.unciv.models.metadata.GameSettings
import com.unciv.models.metadata.GameSetupInfo
import com.unciv.models.metadata.Player
import com.unciv.models.ruleset.RulesetCache
import java.io.File
import java.util.Locale

/**
 * Benchmarks the authority checkpoint path on a generated late-ish large game.
 *
 * Run: `./playtest-sim/run-benchmark.sh` (or `./gradlew :tests:authorityBenchmark -Pbenchmark.args="..."`).
 * This is a developer measurement tool, not a CI gate.
 */
object AuthoritativePerformanceBenchmark {
    @JvmStatic
    fun main(args: Array<String>) {
        var players = 8
        var size = "large"
        var warmupTurns = 10
        var runs = 5
        var seed = 42L
        var outputPath: String? = null
        var i = 0
        while (i < args.size) {
            val value = { args.getOrNull(i + 1) ?: error("${args[i]} needs a value") }
            when (args[i]) {
                "--players" -> { players = value().toInt(); i++ }
                "--size" -> { size = value(); i++ }
                "--turns" -> { warmupTurns = value().toInt(); i++ }
                "--runs" -> { runs = value().toInt(); i++ }
                "--seed" -> { seed = value().toLong(); i++ }
                "--output" -> { outputPath = value(); i++ }
                else -> error("unknown argument ${args[i]}")
            }
            i++
        }
        require(players >= 2 && warmupTurns >= 0 && runs >= 1)
        Gdx.files = HeadlessFiles()
        val game = UncivGame(true)
        UncivGame.Current = game
        game.settings = GameSettings().apply {
            showTutorials = false
            turnsBetweenAutosaves = 1_000_000
            automatedUnitsMoveOnTurnStart = false
        }
        game.files = UncivFiles(Gdx.files)
        RulesetCache.loadRulesets(noMods = true)

        val ruleset = RulesetCache[BaseRuleset.Civ_V_GnK.fullName]!!
        val chosen = ArrayList<Player>()
        chosen.add(Player("Rome", PlayerType.Human, "benchmark-player"))
        for (nation in ruleset.nations.values) {
            if (chosen.size >= players) break
            if (!nation.isMajorCiv || nation.name == "Rome") continue
            chosen.add(Player(nation.name, PlayerType.AI))
        }
        val setup = GameSetupInfo(
            GameParameters().apply {
                baseRuleset = ruleset.name
                difficulty = "King"
                speed = "Quick"
                noBarbarians = true
                numberOfCityStates = 2
                shufflePlayerOrder = false
                victoryTypes = arrayListOf("Time")
                maxTurns = 500
                this.players = chosen
                isOnlineMultiplayer = true
                simultaneousTurns = true
                authoritativeTurnsVersion = 4
            },
            MapParameters().apply {
                type = MapType.pangaea
                mapSize = when (size) {
                    "small" -> MapSize.Small
                    "medium" -> MapSize.Medium
                    "large" -> MapSize.Large
                    "huge" -> MapSize.Huge
                    else -> error("unknown size $size")
                }
                seed = seed
            }
        )
        val generated = GameStarter.startNewGame(setup)
        for (civ in generated.civilizations) {
            if (!civ.isMajorCiv || civ.cities.isNotEmpty()) continue
            val settler = civ.units.getCivUnits().firstOrNull {
                it.hasUnique(com.unciv.models.ruleset.unique.UniqueType.FoundCity, com.unciv.models.ruleset.unique.GameContext.IgnoreConditionals)
            } ?: continue
            val tile = settler.currentTile
            if (tile.isWater || tile.isImpassible() || tile.getOwner() != null) continue
            civ.addCity(tile.position, settler)
        }
        val rome = generated.getCivilization("Rome")
        repeat(warmupTurns) {
            com.unciv.logic.civilization.managers.TurnManager(rome).automateTurn()
            generated.nextTurnPolling()
        }
        generated.setTransients()
        val playerId = chosen.first().playerId
        val romeUnit = generated.getCivilization("Rome").units.getCivUnits().firstOrNull()
            ?: generated.getCivilization("Rome").cities.firstOrNull()?.let { null }
        check(romeUnit != null || generated.getCivilization("Rome").cities.isNotEmpty()) { "generated game has no Rome entity to act on" }
        val intent = if (romeUnit != null)
            TurnIntent(turn = generated.turns, civId = "Rome", type = "unit.rename", unitId = romeUnit.id, name = "Benchmark")
        else
            TurnIntent(turn = generated.turns, civId = "Rome", type = "city.rename", cityId = generated.getCivilization("Rome").cities.first().id, name = "Benchmark")

        fun medianMs(block: () -> Unit): Double {
            block() // warm-up JIT
            val timings = LongArray(runs)
            for (run in 0 until runs) {
                val start = System.nanoTime()
                block()
                timings[run] = System.nanoTime() - start
            }
            timings.sort()
            return timings[runs / 2] / 1_000_000.0
        }

        val plainJson = UncivFiles.gameInfoToString(generated, forceZip = false)
        val previewJson = UncivFiles.gameInfoToString(generated.asPreview())
        val zippedJson = UncivFiles.gameInfoToString(generated, forceZip = true)
        val plainBytes = plainJson.toByteArray(Charsets.UTF_8).size
        val zippedBytes = zippedJson.toByteArray(Charsets.UTF_8).size
        val previewBytes = previewJson.toByteArray(Charsets.UTF_8).size
        val savedGame = zippedJson
        val previewString = previewJson
        val parseMs = medianMs { UncivFiles.gameInfoFromString(savedGame) }
        val parsed = UncivFiles.gameInfoFromString(savedGame)
        val executed = AuthoritativeTurnExecutor.executeInPlace(parsed, playerId, intent)
        check(executed.accepted) { "benchmark intent rejected: ${executed.reason}" }
        val inPlaceMs = medianMs {
            val result = AuthoritativeTurnExecutor.executeInPlace(parsed, playerId, intent)
            check(result.accepted)
        }
        val executeMs = medianMs {
            val result = AuthoritativeTurnExecutor.execute(parsed, playerId, intent)
            check(result.accepted)
        }
        val commitMs = medianMs {
            val result = AuthoritativeTurnExecutor.execute(parsed, playerId, intent)
            check(result.accepted)
            UncivFiles.gameInfoToString(result.gameInfo, forceZip = true)
            UncivFiles.gameInfoToString(result.gameInfo.asPreview())
        }
        val totalTiles = generated.tileMap.values.size
        val totalCities = generated.getCities().count()
        val totalUnits = generated.civilizations.sumOf { it.units.getCivUnitsSize() }
        val report = buildString {
            appendLine("# 权威执行大存档性能基准")
            appendLine()
            appendLine("- 命令行：`./playtest-sim/run-benchmark.sh`（参数：players=$players, size=$size, warmupTurns=$warmupTurns, runs=$runs, seed=$seed）")
            appendLine("- 规模：$totalTiles 地块，$totalCities 城市，$totalUnits 单位")
            appendLine("- 检查点 JSON：${"%,d".format(plainBytes)} 字节；压缩存档：${"%,d".format(zippedBytes)} 字节；预览：${"%,d".format(previewBytes)} 字节")
            appendLine(String.format(Locale.ROOT, "- 客户端解析压缩存档（含 setTransients，中位数）：%.2f ms", parseMs))
            appendLine(String.format(Locale.ROOT, "- 确定性客户端原位应用单条意图（无整档克隆，中位数）：%.2f ms", inPlaceMs))
            appendLine(String.format(Locale.ROOT, "- JSON 隔离副本执行单条意图（回合结算/测试路径，中位数）：%.2f ms", executeMs))
            appendLine(String.format(Locale.ROOT, "- 执行并发布检查点/预览序列化（仅回合边界，中位数）：%.2f ms", commitMs))
            appendLine("- 普通意图：服务端只追加小意图行并推送，客户端按序列号原位应用；已知修订号读取省略 ${"%,d".format(plainBytes)} 字节检查点正文。")
            appendLine("- 说明：数据来自当前开发机 JVM 基准工具，不是 CI 门槛；首次解析与 GC 会影响单次抖动。")
        }
        println(report)
        if (outputPath != null) {
            val file = File(outputPath)
            file.parentFile?.mkdirs()
            file.writeText(report)
        }
    }
}
