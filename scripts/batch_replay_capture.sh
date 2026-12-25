#!/bin/bash
# batch_replay_capture.sh - batch replay capture on Linux (headless, Xvfb)
# Usage: bash batch_replay_capture.sh [candidates.json] [out_root]
#
# How it works:
#   - launches the game with two javaagents: snapshot agent (rw-agent.jar, :41234)
#     and this repo's replay-control agent (rw2-replay-agent.jar, :41235)
#   - capture.py connects to both ports, loads each replay and records NDJSON snapshots
#   - the engine crashes (CME) every few games, so the loop restarts it automatically
#   - finished games are skipped (capture_meta.json exists and snapshots > 0)
#   - each replay is captured from two viewpoints: player 0 and player 1
#
# Layout (override with env vars GAME_DIR / AGENTS_DIR / CAPTURE_PY):
#   $GAME_DIR/                 game root (Rusted Warfare 1.15 desktop port)
#   $GAME_DIR/game-lib.jar     patched game jar
#   $GAME_DIR/libs/            libs (with patched lwjgl.jar)
#   $GAME_DIR/native/          native libraries
#   $GAME_DIR/agents/          rw-agent.jar + rw2-replay-agent.jar
#   $GAME_DIR/replays/         replay files (rw2_probe/ is the temporary staging dir)
#   $GAME_DIR/game.log / agent.log / replay-agent.log
#   $OUT_ROOT/<game>_pid<N>/   capture output (snapshots.ndjson, control.ndjson, capture_meta.json)
#
# candidates.json: a JSON list, each item providing one of path / server_path / local
#   (absolute path to a .replay file) and optionally "frames" for duration estimation.

set -u

CANDIDATES="${1:-candidates.json}"
OUT_ROOT="${2:-out}"
MAX_ATTEMPTS=4
PLAYERS=(0 1)
GAME_DIR="${GAME_DIR:-$HOME/rusted-warfare}"
AGENTS_DIR="${AGENTS_DIR:-$GAME_DIR/agents}"
CAPTURE_PY="${CAPTURE_PY:-$(cd "$(dirname "$0")" && pwd)/capture.py}"
PYTHON="${PYTHON:-python3}"
SNAP_PORT="${SNAP_PORT:-41234}"
CTL_PORT="${CTL_PORT:-41235}"
DISPLAY_NUM="${DISPLAY_NUM:-:99}"

cd "$GAME_DIR" || exit 1

mkdir -p "$OUT_ROOT"

log() { echo "[$(date '+%H:%M:%S')] $*"; }

# ---------- game start / stop ----------
GAME_PID=""
GAME_STARTED_AT=0

start_game() {
    if [[ -n "$GAME_PID" ]] && kill -0 "$GAME_PID" 2>/dev/null; then
        log "game already running pid=$GAME_PID"
        return 0
    fi
    pkill -9 -f 'com.corrodinggames.rts.java.Main' 2>/dev/null || true
    sleep 2

    Xvfb "$DISPLAY_NUM" -screen 0 1280x720x24 +extension GLX +extension RANDR +render -noreset > /tmp/xvfb.log 2>&1 &
    sleep 3

    DISPLAY="$DISPLAY_NUM" nohup java \
        "-javaagent:$AGENTS_DIR/rw-agent.jar=log=$GAME_DIR/agent.log,bridgePort=$SNAP_PORT,aiApi=0,autoAi=0" \
        "-javaagent:$AGENTS_DIR/rw2-replay-agent.jar=port=$CTL_PORT,log=$GAME_DIR/replay-agent.log" \
        -Xmx1000M -Djava.library.path=native \
        -cp "game-lib.jar:libs/*" com.corrodinggames.rts.java.Main \
        > "$GAME_DIR/game.log" 2>&1 &
    GAME_PID=$!
    GAME_STARTED_AT=$(date +%s)
    log "game started pid=$GAME_PID"

    # wait until both agent ports are listening
    local deadline=$(( $(date +%s) + 90 ))
    while (( $(date +%s) < deadline )); do
        if ss -tln 2>/dev/null | grep -q ":$SNAP_PORT " && ss -tln 2>/dev/null | grep -q ":$CTL_PORT "; then
            log "agents ready on $SNAP_PORT + $CTL_PORT"
            return 0
        fi
        sleep 3
    done
    log "FATAL: agents not ready after 90s"
    return 1
}

stop_game() {
    if [[ -n "$GAME_PID" ]] && kill -0 "$GAME_PID" 2>/dev/null; then
        kill -9 "$GAME_PID" 2>/dev/null || true
        sleep 2
    fi
    pkill -9 -f 'com.corrodinggames.rts.java.Main' 2>/dev/null || true
    GAME_PID=""
}

game_alive() {
    [[ -n "$GAME_PID" ]] && kill -0 "$GAME_PID" 2>/dev/null
}

# ---------- health check (CME crash / memory leak restart) ----------
game_healthy() {
    if ! game_alive; then
        return 1
    fi
    # force restart after 3 hours to avoid memory leak slowdowns
    local now=$(date +%s)
    if (( now - GAME_STARTED_AT > 10800 )); then
        log "game uptime > 3h, restarting"
        return 1
    fi
    # if the control agent port died, the game crashed
    if ! ss -tln 2>/dev/null | grep -q ":$CTL_PORT "; then
        return 1
    fi
    return 0
}

# ---------- main loop ----------
log "===== BATCH CAPTURE START ====="
log "candidates: $CANDIDATES"
log "out_root: $OUT_ROOT"
log "players: ${PLAYERS[*]}"

TOTAL_RUNS=0
SUCCESS_RUNS=0
SKIP_RUNS=0
FAIL_RUNS=0

# read candidate paths (accepts path / server_path / local fields)
mapfile -t CAND_PATHS < <(python3 -c "
import json, sys
with open('$CANDIDATES') as f:
    d = json.load(f)
for x in d:
    print(x.get('server_path') or x.get('path') or x.get('local') or '')
" | grep -v '^$')

TOTAL_CANDS=${#CAND_PATHS[@]}
log "total candidates: $TOTAL_CANDS"

for (( ci=0; ci<TOTAL_CANDS; ci++ )); do
    REPLAY_PATH="${CAND_PATHS[$ci]}"
    REPLAY_NAME=$(basename "$REPLAY_PATH" .replay)
    REPLAY_NAME_SAFE=$(echo "$REPLAY_NAME" | sed 's/[^a-zA-Z0-9_-]/_/g')

    for PID in "${PLAYERS[@]}"; do
        TOTAL_RUNS=$((TOTAL_RUNS + 1))
        OUT="$OUT_ROOT/game_${REPLAY_NAME_SAFE}_pid${PID}"

        # skip finished runs
        if [[ -f "$OUT/capture_meta.json" ]]; then
            SNAP_COUNT=$(python3 -c "
import json
try:
    m=json.load(open('$OUT/capture_meta.json'))
    print(m.get('snapshot_messages',0) if m.get('has_state_samples') else 0)
except:
    print(0)
")
            if [[ "$SNAP_COUNT" -gt 0 ]]; then
                SKIP_RUNS=$((SKIP_RUNS + 1))
                log "[$TOTAL_RUNS] SKIP $REPLAY_NAME pid=$PID ($SNAP_COUNT snapshots)"
                continue
            fi
        fi

        # make sure the game is alive
        if ! game_healthy; then
            log "game unhealthy, restarting..."
            stop_game
            start_game || { log "FATAL: cannot start game"; exit 1; }
            log "waiting 40s for full init..."
            sleep 40
        fi

        # default duration; refined below from candidates.json frames when present
        SECONDS=200
        EXACT=$(python3 -c "
import json, os
name = '$REPLAY_NAME.replay'
with open('$CANDIDATES') as f:
    d = json.load(f)
for x in d:
    p = x.get('server_path') or x.get('path') or x.get('local') or ''
    if p.endswith(name) or p.endswith('$REPLAY_NAME.replay'):
        frames = x.get('frames', 0)
        if frames > 0:
            import math
            print(int(math.ceil(frames/30.0)) + 90)
        else:
            print(200)
        break
else:
    print(0)
")
        if [[ "$EXACT" -gt 0 ]]; then SECONDS=$EXACT; fi

        ATTEMPT=1
        OK=false
        while (( ATTEMPT <= MAX_ATTEMPTS )) && ! $OK; do
            log "[$TOTAL_RUNS/$((TOTAL_CANDS*${#PLAYERS[@]}))] $REPLAY_NAME pid=$PID attempt=$ATTEMPT expect=${SECONDS}s"

            mkdir -p "$OUT"
            local_stdout="$OUT/capture_stdout.log"

            # stage the replay into <game>/replays/
            STAGE_DIR="$GAME_DIR/replays/rw2_probe"
            mkdir -p "$STAGE_DIR"
            cp -f "$REPLAY_PATH" "$STAGE_DIR/" 2>/dev/null || {
                log "  ERR cannot copy replay: $REPLAY_PATH"
                FAIL_RUNS=$((FAIL_RUNS + 1))
                break
            }

            set +e
            "$PYTHON" "$CAPTURE_PY" \
                --replay "$REPLAY_PATH" \
                --out "$OUT" \
                --seconds "$SECONDS" \
                --team-id "$PID" \
                --set-team-interval 15 \
                --game-dir "$GAME_DIR" \
                --snapshot-port "$SNAP_PORT" \
                --control-port "$CTL_PORT" \
                > "$local_stdout" 2>&1
            local_rc=$?
            set -e

            if [[ $local_rc -eq 0 ]] && [[ -f "$OUT/capture_meta.json" ]]; then
                SNAP=$(python3 -c "
import json
m=json.load(open('$OUT/capture_meta.json'))
print(m.get('snapshot_messages',0))
")
                if [[ "$SNAP" -gt 0 ]]; then
                    OK=true
                    SUCCESS_RUNS=$((SUCCESS_RUNS + 1))
                    log "  OK snapshots=$SNAP"
                    break
                fi
            fi

            log "  FAIL rc=$local_rc attempt=$ATTEMPT"
            ATTEMPT=$((ATTEMPT + 1))

            # after a failure, check whether the game crashed
            if ! game_alive; then
                log "  game crashed, restarting..."
                stop_game
                start_game || { log "FATAL: cannot restart"; exit 1; }
                sleep 40
            else
                sleep 5
            fi
        done

        if ! $OK; then
            FAIL_RUNS=$((FAIL_RUNS + 1))
            log "  GIVE UP after $MAX_ATTEMPTS attempts"
        fi

        # periodic progress log
        if (( TOTAL_RUNS % 10 == 0 )); then
            log "===== PROGRESS: $TOTAL_RUNS total, $SUCCESS_RUNS ok, $SKIP_RUNS skip, $FAIL_RUNS fail ====="
        fi
    done
done

stop_game

log "===== DONE ====="
log "total=$TOTAL_RUNS success=$SUCCESS_RUNS skip=$SKIP_RUNS fail=$FAIL_RUNS"
