# RWreplayCollector

《铁锈战争》（Rusted Warfare）**v1.15 桌面版**的回放采集器：让运行中的游戏自动加载 `.replay` 回放、控制播放速度、切换本地队伍视角，并把对局快照批量录成 NDJSON。

- **回放控制 agent**（`agent/`）：一个纯反射的 Java javaagent，挂在游戏 JVM 上，经本机 TCP 端口收发 JSON 指令，不修改任何游戏文件，也不写回放。
- **采集脚本**（`scripts/capture.py`）：连两个本地端口（回放控制 + 快照输出），载入一局回放、切到指定玩家视角、把快照流落盘。
- **批量脚本**（`scripts/batch_replay_capture.sh`）：Linux 无头（Xvfb）下按候选列表连续跑很多局，崩了自动重启游戏，断点续跑。

> 仅限单机与离线回放研究使用，请自备正版游戏。本仓库不包含任何游戏本体文件（jar / native / 地图 / 回放数据）。

---

## 目录结构

```
RWreplayCollector/
├─ agent/
│  ├─ src/rw2/ReplayAgent.java   # 回放控制 javaagent（反射，针对 1.15 混淆名）
│  ├─ build.ps1 / build.sh       # 构建脚本（Windows / Linux）
│  ├─ manifest.txt               # Premain-Class 清单
│  └─ dist/rw2-replay-agent.jar  # 构建产物（不入库，自己编）
├─ scripts/
│  ├─ capture.py                 # 单局采集：loadReplay + setTeam + 收快照
│  └─ batch_replay_capture.sh    # 批量采集循环（Linux）
├─ examples/
│  └─ candidates.example.json    # 批量采集的候选列表格式示例
├─ LICENSE                       # MIT
└─ README.md
```

## 依赖

1. **游戏**：Rusted Warfare v1.15 桌面版（Java 版），且可被 `java -cp game-lib.jar:libs/* com.corrodinggames.rts.java.Main` 启动。
2. **JDK**：Java 8 及以上（`javac --release 8` 可编译即可）。
3. **快照 agent**：本仓库只提供“回放控制”这一半；快照流（单位/迷雾/地图 NDJSON，端口 `41234`）需要另挂一个快照 agent，例如 Rusted Warfare LLM Pilot 项目里的 `rw-agent.jar`（参数 `bridgePort=41234,aiApi=0,autoAi=0`），或自备兼容实现。
4. **Linux 批量采集**：`xvfb`（无头显示）、`ss`（检测端口）。

## 构建

```bash
# Linux / macOS
bash agent/build.sh

# Windows (PowerShell)
powershell -ExecutionPolicy Bypass -File agent/build.ps1
```

产物：`agent/dist/rw2-replay-agent.jar`。

## 快速开始（单局）

1. 先把两个 jar 放进游戏目录的 `agents/`（`rw-agent.jar` 与 `rw2-replay-agent.jar`）。
2. 用两个 javaagent 启动游戏：

```bash
java \
  -javaagent:agents/rw-agent.jar=log=agent.log,bridgePort=41234,aiApi=0,autoAi=0 \
  -javaagent:agents/rw2-replay-agent.jar=port=41235,log=replay-agent.log \
  -Xmx1000M -Djava.library.path=native \
  -cp "game-lib.jar:libs/*" com.corrodinggames.rts.java.Main &
```

3. 采集一局（路径含空格请加引号）：

```bash
python scripts/capture.py \
  --replay "/abs/path/to/Some Map (2p) [v1.15] (1 Jan 2026 12.00.00).replay" \
  --out out/game1 \
  --seconds 150 \
  --team-id 0 \
  --game-dir /path/to/game
```

输出目录：

| 文件 | 内容 |
|---|---|
| `snapshots.ndjson` | 快照 agent 发来的原始 NDJSON（snapshot / map / pedia 消息） |
| `control.ndjson`  | 回放控制 agent 的每条应答 |
| `capture_meta.json` | 起止 tick、消息计数、队伍切换结果、是否采到有效样本 |

## 批量采集（Linux，无头）

```bash
cp examples/candidates.example.json candidates.json   # 改成你自己的回放路径
GAME_DIR=/path/to/game bash scripts/batch_replay_capture.sh candidates.json out
```

- 候选列表是 JSON 数组，每项提供 `path`（或 `server_path` / `local`）字段，可选 `frames` 用来估算每局采集时长。
- 每个回放默认采两个视角（玩家 0 / 玩家 1），已完成的局（`capture_meta.json` 存在且 `snapshot_messages > 0`）会自动跳过。
- 游戏每几局可能因引擎自身问题崩一次，脚本会自动重启并重试。

可用环境变量：`GAME_DIR`、`AGENTS_DIR`、`CAPTURE_PY`、`PYTHON`、`SNAP_PORT`（默认 41234）、`CTL_PORT`（默认 41235）、`DISPLAY_NUM`（默认 `:99`）。

## 回放控制协议（127.0.0.1:41235，一行一个 JSON）

请求：

| 请求 | 说明 |
|---|---|
| `{"cmd":"loadReplay","path":"rw2_probe/xxx.replay","speed":1.0,"team":0}` | 载入回放（`path` 必须相对 `<game>/replays/`），可选速度与本地队伍 |
| `{"cmd":"speed","speed":2.0}` | 改游戏速度倍率 |
| `{"cmd":"status"}` | 查询 `tick / replayEngine / replayPlaying / replayDone / gameSpeed / bsTeam / map` |
| `{"cmd":"teams"}` | 列出全部队伍（id、是否为 AI、当前本地队伍） |
| `{"cmd":"setTeam","id":0}` | 切换本地队伍（切视角 / 视野归属） |
| `{"cmd":"quit"}` | 断开当前客户端连接 |

应答：`{"type":"result","cmd":"...","status":"...","message":"..."}`

agent 启动参数（`-javaagent:rw2-replay-agent.jar=...`）：

- `port=41235`：监听端口（只绑 `127.0.0.1`）
- `log=rw2-replay-agent.log`：日志文件

## 适配说明

`ReplayAgent.java` 里的类名/字段名都是 1.15 桌面版的混淆名（`GameEngine = com.corrodinggames.rts.gameFramework.l`、`ReplayEngine = com.corrodinggames.rts.gameFramework.ba`、`Team = com.corrodinggames.rts.game.n` 等），文件头注释里有完整映射表。换游戏版本后这些名字可能变化，需要按新版重新对照。

## License

MIT，见 [LICENSE](LICENSE)。

## 免责声明

本项目仅用于单机游戏与离线回放的学习、研究与数据分析。请使用正版游戏，不要用于任何联机/对战场景；因违规使用造成的一切后果由使用者自负。
