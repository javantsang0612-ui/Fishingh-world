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
mkdir -p "$out"
"$jdk/javac" -Xlint:-rawtypes,-unchecked -proc:none --release 25 -cp "$cp" -d "$out" $(find "$here/src/io" -name '*.java') 2>&1 | grep -v '^Note:\|^Picked up' || true
[ -n "$(find "$out" -name 'AutoFishClient.class')" ] || { echo "Compile failed"; exit 1; }
if [ -n "$tout" ]; then
  mkdir -p "$tout"
  "$jdk/javac" -proc:none --release 25 -cp "$out:$cp" -d "$tout" $(find "$here/tests" -name '*.java') 2>&1 | grep -v '^Note:\|^Picked up' || true
  "$jdk/java" -cp "$tout:$out:$cp" io.github.worldautofish.OfflineTests 2>&1 | grep -v '^Picked up' | grep -v '^PASS' | tail -15
fi
