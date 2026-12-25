#!/usr/bin/env bash
# Build rw2-replay-agent.jar (pure reflection javaagent, no game jar needed).
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd)"
src="$root/src"
classes="$root/classes"
dist="$root/dist"
manifest="$root/manifest.txt"

rm -rf "$classes"
mkdir -p "$classes" "$dist"

cat > "$manifest" <<'EOF'
Premain-Class: rw2.ReplayAgent
Can-Redefine-Classes: false
Can-Retransform-Classes: false
EOF

mapfile -t sources < <(find "$src" -name '*.java' -type f | sort)
javac --release 8 -encoding UTF-8 -d "$classes" "${sources[@]}"
jar cfm "$dist/rw2-replay-agent.jar" "$manifest" -C "$classes" .
echo "OK: $dist/rw2-replay-agent.jar"
