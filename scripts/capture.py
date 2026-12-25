# -*- coding: utf-8 -*-
"""Load a `.replay` into a running Rusted Warfare 1.15 JVM and capture snapshots.

The game must be started with two javaagents:

  - snapshot agent (e.g. rw-agent.jar from the Rusted Warfare LLM Pilot project)
        -> unit / fog / map snapshots as NDJSON on 127.0.0.1:41234
  - this repository's `rw2-replay-agent.jar`
        -> replay control (loadReplay / speed / setTeam / status) on 127.0.0.1:41235

Usage::

    python capture.py \
        --replay "/abs/path/to/Some Map (2p) [v1.15] (1 Jan 2026 12.00.00).replay" \
        --out out/game1 --seconds 150 --team-id 0 --game-dir /path/to/game

Output::

    <out>/snapshots.ndjson    raw snapshot / map / pedia messages
    <out>/control.ndjson      replay-agent replies
    <out>/capture_meta.json   ticks, counters, errors
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import socket
import sys
import threading
import time


def connect(port: int, timeout_s: float) -> socket.socket:
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        try:
            s = socket.create_connection(("127.0.0.1", port), timeout=2)
            s.settimeout(1)
            return s
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(0.5)
    raise RuntimeError("connect %d failed: %r" % (port, last))


def send_line(s: socket.socket, obj: dict) -> None:
    s.sendall((json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8"))


def drain_control(sock: socket.socket, out_path: str, stop: threading.Event,
                  replies: list) -> None:
    with open(out_path, "w", encoding="utf-8") as fo:
        while not stop.is_set():
            try:
                data = sock.recv(65536)
            except socket.timeout:
                continue
            except Exception:  # noqa: BLE001
                break
            if not data:
                break
            text = data.decode("utf-8", "replace")
            for line in text.splitlines():
                if not line.strip():
                    continue
                fo.write(line + "\n")
                fo.flush()
                try:
                    replies.append(json.loads(line))
                except Exception:  # noqa: BLE001
                    pass


def drain_snapshots(sock: socket.socket, out_path: str, stop: threading.Event,
                    stats: dict) -> None:
    buf = b""
    with open(out_path, "w", encoding="utf-8") as fo:
        while not stop.is_set():
            try:
                data = sock.recv(65536)
            except socket.timeout:
                continue
            except Exception:  # noqa: BLE001
                break
            if not data:
                break
            buf += data
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                if not line.strip():
                    continue
                try:
                    msg = json.loads(line.decode("utf-8", "replace"))
                except Exception:  # noqa: BLE001
                    continue
                fo.write(line.decode("utf-8", "replace") + "\n")
                t = msg.get("type")
                stats[t] = stats.get(t, 0) + 1
                if t == "snapshot":
                    tick = msg.get("tick")
                    stats["first_tick"] = stats.get("first_tick", tick)
                    stats["last_tick"] = tick
                    stats["last_snapshot_at"] = time.time()
                    pidx = msg.get("playerIndex")
                    if pidx is not None:
                        recent = stats.setdefault("recent_pidx", [])
                        recent.append(pidx)
                        if len(recent) > 50:
                            del recent[:len(recent) - 50]
                    stats["teams"] = sorted(set(stats.get("teams", [])) |
                                            ({pidx} if pidx is not None else set()))
                stats["last_msg_at"] = time.time()
        fo.flush()


def wait_teams(ctl: socket.socket, replies: list, timeout: float = 120) -> list:
    """Poll the `teams` command until a roster is returned (drain_control fills replies)."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        seen = len(replies)
        send_line(ctl, {"cmd": "teams"})
        t_end = time.time() + 4
        while time.time() < t_end:
            time.sleep(0.3)
            for r in replies[seen:]:
                if r.get("cmd") != "teams" or r.get("status") != "ok":
                    continue
                msg = r.get("message") or ""
                if "count=" not in msg:
                    continue
                ids = [int(x) for x in re.findall(r"id=(-?\d+)", msg)]
                m = re.search(r"count=(\d+)", msg)
                if m:
                    ids = ids[:int(m.group(1))]
                return ids
    return []


def wait_replay_ready(ctl: socket.socket, replies: list, timeout: float = 150) -> bool:
    """Wait until the replay engine is really up (`replayEngine=true`) before switching team."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        seen = len(replies)
        send_line(ctl, {"cmd": "status"})
        t_end = time.time() + 4
        while time.time() < t_end:
            time.sleep(0.3)
            for r in replies[seen:]:
                if r.get("cmd") == "status" and r.get("status") == "ok":
                    if "replayEngine=true" in (r.get("message") or ""):
                        return True
    return False


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--replay", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--seconds", type=float, default=120)
    ap.add_argument("--snapshot-port", type=int, default=41234)
    ap.add_argument("--control-port", type=int, default=41235)
    ap.add_argument("--speed-times", type=float, default=0,
                    help="载入后把游戏速度设为该倍率（0=保持默认 1x，快进会破坏 tick==frame）")
    ap.add_argument("--connect-timeout", type=float, default=90)
    ap.add_argument("--game-dir", default=os.environ.get("RW_GAME_DIR", "./game"),
                    help="游戏根目录（需有 replays/ 子目录；也可用环境变量 RW_GAME_DIR）")
    ap.add_argument("--no-stage", action="store_true",
                    help="不复制回放到游戏 replays 目录（默认必须复制）")
    ap.add_argument("--team-id", type=int, default=None,
                    help="载入后把本地队伍切到该玩家 id（不传则保留引擎默认视角，常为观战者 20）")
    ap.add_argument("--auto-team", action="store_true",
                    help="载入后自动选第一个真实玩家队伍（id>=0 且非观战者）并切换")
    ap.add_argument("--set-team-interval", type=float, default=15,
                    help="采集循环里每隔 N 秒重发一次 setTeam，防止引擎观战者逻辑重置视角 "
                         "(0=只在载入后发一次)")
    a = ap.parse_args()

    replay = os.path.abspath(a.replay)
    if not os.path.isfile(replay):
        print("[ERR] replay not found:", replay)
        return 2

    # ReplayEngine resolves paths as base + "replays/" + name; an absolute path breaks it,
    # so the replay has to be copied into <game>/replays/ first.
    if a.no_stage:
        load_arg = replay
    else:
        stage_dir = os.path.join(a.game_dir, "replays", "rw2_probe")
        os.makedirs(stage_dir, exist_ok=True)
        with open(replay, "rb") as fp:
            tag = hashlib.sha256(fp.read()).hexdigest()[:12]
        name = "e2_%s.replay" % tag
        shutil.copyfile(replay, os.path.join(stage_dir, name))
        load_arg = "rw2_probe/" + name
        print("[..] staged replay ->", os.path.join(stage_dir, name))
    os.makedirs(a.out, exist_ok=True)

    print("[..] connecting control :%d (game must be running)" % a.control_port)
    ctl = connect(a.control_port, a.connect_timeout)
    print("[OK] control connected")
    print("[..] connecting snapshots :%d" % a.snapshot_port)
    snap = connect(a.snapshot_port, a.connect_timeout)
    print("[OK] snapshot connected")

    stop = threading.Event()
    stats: dict = {}
    replies: list = []
    t1 = threading.Thread(target=drain_snapshots,
                          args=(snap, os.path.join(a.out, "snapshots.ndjson"),
                                stop, stats))
    t1.daemon = True
    t1.start()
    t2 = threading.Thread(target=drain_control,
                          args=(ctl, os.path.join(a.out, "control.ndjson"),
                                stop, replies))
    t2.daemon = True
    t2.start()

    send_line(ctl, {"cmd": "status"})
    send_line(ctl, {"cmd": "loadReplay", "path": load_arg})
    print("[..] loadReplay sent:", load_arg)

    team_id = a.team_id
    if a.auto_team or team_id is not None:
        # Must wait until the replay is loaded: teams from the main menu cannot be switched to.
        ready = wait_replay_ready(ctl, replies)
        print("[..] replay ready:", ready)
        # The roster is rebuilt after loadReplay; wait until >=2 real (non-spectator) ids exist.
        roster = []
        deadline = time.time() + 90
        while time.time() < deadline:
            roster = wait_teams(ctl, replies, timeout=10)
            real_players = [t for t in roster if t >= 0 and t not in (20, 50)]
            if len(real_players) >= 2:
                break
            time.sleep(2)
        print("[..] roster settled:", roster)
        if not roster:
            print("[!!] roster empty after 90s, SKIP setTeam (let replay run naturally)")
            team_id = None
        else:
            if a.auto_team and roster:
                cands = [t for t in roster if t >= 0 and t not in (20, 50)]
                if cands:
                    team_id = min(cands)
            if team_id is not None:
                send_line(ctl, {"cmd": "setTeam", "id": team_id})
                print("[..] setTeam sent:", team_id)
                time.sleep(3)
                # Verify the switch took effect: snapshot playerIndex should become team_id.
                deadline = time.time() + 60
                pidx_settled = False
                while time.time() < deadline:
                    if team_id in stats.get("teams", []):
                        rp = stats.get("recent_pidx") or []
                        if len(rp) >= 5 and all(p == team_id for p in rp[-5:]):
                            pidx_settled = True
                            break
                    time.sleep(1)
                if not pidx_settled:
                    print("[..] setTeam retry:", team_id, "(pidx not settled within 60s)")
                    send_line(ctl, {"cmd": "setTeam", "id": team_id})
                    time.sleep(5)

    started = None
    t0 = time.time()
    last_status = 0.0
    last_set_team = 0.0
    while time.time() - t0 < a.seconds:
        time.sleep(1)
        now = time.time()
        if now - last_status >= 5:
            send_line(ctl, {"cmd": "status"})
            last_status = now
        # Re-send setTeam periodically: the spectator logic sometimes resets the view.
        if (team_id is not None and a.set_team_interval > 0
                and now - last_set_team >= a.set_team_interval):
            send_line(ctl, {"cmd": "setTeam", "id": team_id})
            last_set_team = now
        if started is None and stats.get("snapshot"):
            started = now
            print("[OK] snapshots flowing, tick=%s" % stats.get("last_tick"))
            if a.speed_times > 0:
                send_line(ctl, {"cmd": "speed", "speed": float(a.speed_times)})
                print("[..] game speed x%s requested" % a.speed_times)
        last = stats.get("last_msg_at", 0)
        if started and now - max(last, started) > 20:
            print("[OK] no messages for 20s, stop")
            break

    stop.set()
    try:
        ctl.close()
    except Exception:  # noqa: BLE001
        pass
    try:
        snap.close()
    except Exception:  # noqa: BLE001
        pass
    time.sleep(0.5)

    meta = {
        "replay": replay,
        "load_arg": load_arg,
        "seconds": round(time.time() - t0, 1),
        "snapshot_messages": stats.get("snapshot", 0),
        "map_messages": stats.get("map", 0),
        "pedia_messages": stats.get("pedia", 0),
        "first_tick": stats.get("first_tick"),
        "last_tick": stats.get("last_tick"),
        "teams": stats.get("teams", []),
        "requested_team_id": team_id,
        "reply_count": len(replies),
        "control_replies": replies[-10:],
        "has_state_samples": stats.get("snapshot", 0) > 0,
        "has_visibility": None,
    }
    with open(os.path.join(a.out, "capture_meta.json"), "w", encoding="utf-8") as fo:
        json.dump(meta, fo, ensure_ascii=False, indent=1)
    print(json.dumps(meta, ensure_ascii=False, indent=1))
    return 0 if meta["has_state_samples"] else 1


if __name__ == "__main__":
    sys.exit(main())
