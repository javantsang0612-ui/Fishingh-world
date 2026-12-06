#!/usr/bin/env bash
# Compiles the mod and runs its offline tests.
#   mod/build.sh <classes dir> [<test classes dir>]
# MOD_CP_FILE names a one-line file holding the compile classpath: the Minecraft 26.2 client jar
# (Mojang names), Fabric Loader, the Fabric API module jars and Minecraft's libraries.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cp_file="${MOD_CP_FILE:-/tmp/claude-0/s/324552477305/scratchpad/deps/cp.txt}"
jdk="${JAVA25_BIN:-/usr/lib/jvm/java-25-openjdk-amd64/bin}"
out="${1:?classes dir}"; tout="${2:-}"
[ -f "$cp_file" ] || { echo "No classpath file at $cp_file (set MOD_CP_FILE)"; exit 2; }
cp="$(cat "$cp_file")"
# The classpath entries are relative to the folder that holds the deps folder.
case "$out" in /*) ;; *) out="$PWD/$out";; esac
if [ -n "$tout" ]; then case "$tout" in /*) ;; *) tout="$PWD/$tout";; esac; fi
cd "$(dirname "$cp_file")/.."
mkdir -p "$out"
"$jdk/javac" -Xlint:-rawtypes,-unchecked -proc:none --release 25 -cp "$cp" -d "$out" $(find "$here/src/io" -name '*.java') 2>&1 | grep -v '^Note:\|^Picked up' | head -40 || true
[ -n "$(find "$out" -name 'AutoFishClient.class')" ] || { echo "Compile failed"; exit 1; }
if [ -n "$tout" ]; then
  mkdir -p "$tout"
  "$jdk/javac" -proc:none --release 25 -cp "$out:$cp" -d "$tout" $(find "$here/tests" -name '*.java') 2>&1 | grep -v '^Note:\|^Picked up' || true
  "$jdk/java" -cp "$tout:$out:$cp" io.github.worldautofish.OfflineTests 2>&1 | grep -v '^Picked up' | grep -v '^PASS' | tail -15
  # The game-side glue of the online integration that runs without the game (state, commands, HUD rules).
  "$jdk/java" -Dmod.src="$here/src" -cp "$tout:$out:$cp" io.github.worldautofish.GlueTests 2>&1 | grep -v '^Picked up' | grep -v '^PASS' | tail -40
  # The F7 miner in the offline mine simulator: simulator checks, then the baseline (1.14.3) and current miner in every scenario.
  "$jdk/java" -cp "$tout:$out:$cp" io.github.worldautofish.mine.MineTests 2>&1 | grep -v '^Picked up\|^WARNING' | grep -v '^PASS' | tail -40
  "$jdk/java" -cp "$tout:$out:$cp" io.github.worldautofish.AutoReplyTests 2>&1 | grep -v '^Picked up' | tail -15
  "$jdk/java" -cp "$tout:$out:$cp" io.github.worldautofish.ScheduleTests 2>&1 | grep -v '^Picked up' | tail -15
  # The cloud package runs outside the game, so it must not use the game's classes.
  if grep -rlE '^import (static )?(net\.minecraft|com\.mojang|net\.fabricmc)\.' "$here/src/io/github/worldautofish/cloud"; then
    echo "The cloud package must not import Minecraft, Mojang or Fabric classes"; exit 1
  fi
  # Its tests talk to a stand-in backend on 127.0.0.1 and keep their files under the test classes dir.
  mkdir -p "$tout/cloud-tests-work"
  "$jdk/java" -Dcloudtests.dir="$tout/cloud-tests-work" -cp "$tout:$out:$cp" io.github.worldautofish.cloud.CloudTests 2>&1 | grep -v '^Picked up' | grep -v '^PASS' | tail -40
fi
