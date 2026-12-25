# Build rw2-replay-agent.jar (pure reflection javaagent, no game jar needed).
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src = Join-Path $root "src"
$classes = Join-Path $root "classes"
$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force -Path $classes, $dist | Out-Null
Get-ChildItem -Recurse -File $src -Filter *.java | ForEach-Object { $_.FullName } |
    Set-Content -Encoding ASCII (Join-Path $root "sources.txt")
& javac --release 8 -encoding UTF-8 -d $classes "@$(Join-Path $root 'sources.txt')"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
$manifest = Join-Path $root "manifest.txt"
& jar cfm (Join-Path $dist "rw2-replay-agent.jar") $manifest -C $classes .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }
Write-Output "OK: $(Join-Path $dist 'rw2-replay-agent.jar')"
