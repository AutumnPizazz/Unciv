# playtest-sim — 本地双客户端同时回合试玩模拟

这个目录提供旧同步协议与 v3 权威意图队列的可复现模拟。旧协议中，两个独立的 `GameInfo` 客户端（A / B）各自行动、各自上传操作，其中一个按
`WorldScreen.finishSimultaneousTurn` 的流程结算，然后双方重新下载并逐字节比对状态。

## 跑一次

```bash
./playtest-sim/run.sh              # 默认使用测试内置的 HttpServer，不依赖 Go
./playtest-sim/run.sh real         # 仅供拥有本地私有 server-go/ 副本的维护者联调
./playtest-sim/run.sh authority    # v3 权威意图队列：真实 Go + 两个 Kotlin 会话，同样需要私有副本
./playtest-sim/run.sh fullgame     # 权威完整对局：GameStarter 小型对局到 Time 胜利，同样需要私有副本
./playtest-sim/run.sh ui           # 权威真实桌面窗口验收（LWJGL + 真实 Go，需要显示或 Xvfb）
./playtest-sim/run-benchmark.sh    # 生成大存档并测量权威解析/执行/发布耗时
./playtest-sim/run-android.sh      # 构建 Android 调试包；有在线 adb 设备时安装并做启动冒烟
```

Go 服务端已闭源。`real` / `authority` / `fullgame` / `ui` 模式使用维护者已有的本地副本。

`authority` 使用独立待确认日志和已发布检查点，验证改名后移动、并发购兵、冲突/非法/执行异常请求拒绝、请求重试及会话重启、未发布执行接管、跨回合迟到请求和最终检查点一致。`fullgame` 通过真实 Go 从 `GameStarter` 新局推进到 Time 胜利；`ui` 在真实 LWJGL 窗口中点击 `AlertPopup`、地图单击移动单位和 `NextTurnButton`；`run-benchmark.sh` 输出大存档性能报告；`run-android.sh` 在无设备时至少验证 APK 构建和清单，有设备时安装启动。阶段结论见 [权威执行验收](../docs/zh/UncivCN/Simultaneous-authority.md)。

`config.properties` 由脚本生成：有 `server=` 时测试连外部服务器，留空时测试自建
内置服务器。没有这个文件（也没有 `-Dplaytest.sim.enabled=true`）时，测试会被
JUnit `Assume` 跳过，因此不影响常规 `./gradlew :tests:test`。

## 测试产物

每次运行会创建 `.local/playtest-sim.*` 目录，日志路径见脚本输出。
可用 `PLAYTEST_OUTPUT_ROOT` 指定产物根目录。`authority` 的结论写入 `logs/authority-report.md`，最终检查点保存在 `clients/final.json`；`fullgame` 写入 `logs/fullgame-report.md` 和 `clients/fullgame-final.json`；`ui` 写入 `logs/ui-report.md`；基准脚本写入 `.local/benchmark.*/performance-report.md`。

| 路径 | 内容 |
| --- | --- |
| `logs/report.md` | 人类可读的完整过程报告 |
| `logs/simulation.log` | 同样的逐行日志 |
| `clients/clientA/`、`clients/clientB/` | 每回合上传的 `*.ops.json`、下载的 `*.sav`、状态指纹 `*.state.txt` |
| `server/` | real 模式：Go 服务端的临时 SQLite 与 `server.log`；embedded 模式：内置服务器的 `files/`、`operations/` 转储 |

## 模拟覆盖了什么

- **第 1 回合**：A、B 各自移动单位并做一处 state 改动（文明变量 / 地块改良），
  双方独立上传 → 结算 → 双方下载一致。
- **第 2 回合**：A 先行动上传，然后**中途重载**（丢本地操作日志、把操作序号
  重新播种为墙上时钟），再移动一次并提交。结算必须同时保住重载前后的两批操作
  ——这正是「重载后复用操作序号导致新操作被静默丢弃」那个回归。
- **第 3 回合**：换另一个客户端做结算者，再做一轮移动 + state 改动。
- **重开投票（仅 Go 模式）**：并发提交不丢票，重连恢复投票并下载新局；多数反对不重开，超时未投计为同意，并发时只有一个客户端领到重开资格。

## 相关代码

- 测试主体：`tests/src/com/unciv/logic/multiplayer/SimultaneousTurnPlaytestSimulation.kt`
- 权威完整对局：`tests/src/com/unciv/logic/multiplayer/AuthoritativeTurnFullGameSimulation.kt`
- 桌面真实界面验收：`tests/src/com/unciv/dev/AuthoritativeDesktopUiAcceptance.kt`
- 大存档基准：`tests/src/com/unciv/dev/AuthoritativePerformanceBenchmark.kt`
- 被复刻的客户端记录语义：`core/src/com/unciv/ui/screens/worldscreen/WorldScreen.kt`
- 操作捕获/拆分/合并：`core/src/com/unciv/logic/multiplayer/SimultaneousTurnOperations.kt`
- 回放：`core/src/com/unciv/logic/multiplayer/SimultaneousTurnReplay.kt`
