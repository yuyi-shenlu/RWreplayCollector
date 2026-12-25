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

## 能采到什么

每局采集产出三个文件（见上表），其中 `snapshots.ndjson` 是主体，一行一条 JSON 消息，主要包含：

| 消息 `type` | 内容 |
|---|---|
| `map` | 地图信息：瓦片尺寸（`tilesW/tilesH`、`tileW/tileH`）、资源点坐标列表 `resources`、瓦片地图 `rows` + `legend`（land / water / bridge / ...） |
| `pedia` | 单位资料库：每种单位/建筑的 `name / display / price / tech / hp`、攻击属性 `atk`、占地 `fp`、是否建筑 `building`、是否建造者 `builder`、可造列表 `builds` |
| `snapshot` | 核心快照，回放中大约每 0.5 秒（15 tick）一条，字段见下 |
| `unit_kill` | 击杀事件：击杀/被杀双方队伍与玩家、单位 id 与类型、伤害 `damage`、是否暴击 `critical` |
| `aiControl` | AI 托管面板状态（仅当快照 agent 开启时才有） |

一条 `snapshot` 里能拿到：

- **时间 / 视角**：`tick`、`timeMs`、`matchId`、`playerIndex`（当前是哪个玩家的视角）
- **自己经济**：`team.funds`（资金）、`income`（收入）、`expense`（支出）、`ai`
- **全部队伍**：`teams[]`——每个队伍的 `id / self / enemy / name / ai / defeated / wipedOut`
- **单位列表**：`own` 己方、`enemy` 敌方、`allies` 盟友。每个单位：`id`、`t`（类型，如 `extractor` / `landFactory` / `c_tank`）、`x / y` 坐标、`dir` 朝向、`hp / maxHp`、`bld` 是否建筑、`q / queue / prog`（生产队列与进度）、`act` 当前行为（`idle`、`move@(x,y)`、`attackMove@(x,y)`、`attack→目标类型#id`、`repair→建筑#id`、`build@(x,y)`）、敌方单位的 `team`
- **视野 / 迷雾**：`fog`（九宫格 `NW/N/NE/W/C/E/SW/S/SE` 视野系数）、`fogGrid`（整张地图逐格可见性，游程编码）
- **其他**：`ghosts`（记忆中已消失的敌人残影）、`delegated` / `groups`（多人 / AI 委派分组）

因为快照是“以某个玩家为视角”的，同一个回放换个 `--team-id` 就是另一个玩家的视角（`own` / `enemy` 互换、迷雾不同），同一局可以采出双视角数据。

一条精简后的 `snapshot` 长这样：

```json
{"type":"snapshot","tick":6705,"timeMs":22574,"playerIndex":0,
 "team":{"id":0,"funds":50741,"income":35,"expense":0,"ai":true},
 "teams":[{"id":0,"self":true,"enemy":false,"ai":true,"defeated":false,"wipedOut":false}],
 "own":[{"id":3,"t":"commandCenter","x":1150,"y":710,"dir":-90.0,"hp":4000,"maxHp":4000,"bld":true,"q":0,"act":"idle"}],
 "enemy":[{"id":1,"t":"airFactory","x":1910,"y":590,"hp":1000,"maxHp":1000,"bld":true,"q":1,
           "queue":[{"t":"110","n":1,"prog":0.54}],"team":2,"act":"idle"}],
 "fog":{"NW":0.0,"N":0.0,"C":0.0,"S":0.0,"SE":0.0}}
```

> 说明：`snapshot` 的具体字段由快照 agent（如 `rw-agent.jar`）生成并推送，不同版本可能有增删；本仓库负责载入回放、切视角，并把收到的所有消息原样写入 `snapshots.ndjson`。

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
