#!/usr/bin/env bash
# check-mixins.sh [--update-baseline|--no-baseline] [JAR]:
# Checks the compiled, reobfuscated mixins of the packaged jar against Forge 1.20.1 SRG classes
# using tools/MixinCheck.java. By default enforces port/mixin-check-baseline.txt so any new missing
# @Shadow, selector, @At target, or handler mismatch fails with a non-zero exit code.
set -euo pipefail
cd "$(dirname "$0")/.."

MODE=baseline
BASELINE=port/mixin-check-baseline.txt
JAR=""
while [ $# -gt 0 ]; do
  case "$1" in
    --update-baseline) MODE=update ;;
    --no-baseline) MODE=raw ;;
    --baseline) shift; BASELINE="${1:?missing baseline path}" ;;
    -h|--help)
      echo "Usage: tools/check-mixins.sh [--update-baseline|--no-baseline|--baseline FILE] [JAR]"
      exit 0
      ;;
    *) JAR="$1" ;;
  esac
  shift
done

java_major() {
  local bin="$1"
  [ -x "$bin" ] || return 1
  local ver
  ver=$(env -u JDK_JAVA_OPTIONS "$bin" -version 2>&1 | head -n 1 | sed -nE 's/.*version "([0-9]+).*/\1/p')
  [ -n "$ver" ] && [ "$ver" -ge 24 ]
}

find_java() {
  local candidate
  for env_var in JAVA27 JAVA25 JAVA24 JAVA_HOME; do
    local dir="${!env_var:-}"
    if [ -n "$dir" ]; then
      for bin in "$dir/bin/java" "$dir/bin/java.exe"; do
        if java_major "$bin"; then echo "$bin"; return 0; fi
      done
    fi
  done
  for bin in \
    /usr/lib/jvm/temurin-27-jdk-amd64/bin/java \
    /usr/lib/jvm/temurin-25-jdk-amd64/bin/java \
    /usr/lib/jvm/temurin-24-jdk-amd64/bin/java \
    /usr/lib/jvm/java-25-openjdk-amd64/bin/java \
    /usr/lib/jvm/java-24-openjdk-amd64/bin/java \
    "/c/Program Files/Java/jdk-27/bin/java.exe" \
    "/c/Program Files/Java/jdk-25/bin/java.exe" \
    "/c/Program Files/Java/jdk-24/bin/java.exe" \
    "$(command -v java 2>/dev/null || true)"; do
    if [ -n "$bin" ] && java_major "$bin"; then echo "$bin"; return 0; fi
  done
  return 1
}

JAVA=$(find_java) || {
  echo "error: JDK 24+ is required to run tools/MixinCheck.java (set JAVA25 or JAVA27)" >&2
  exit 1
}

if [ -z "$JAR" ]; then
  JAR=$(ls -t build/dist/legacyconnector-forge-*.jar 2>/dev/null | head -n 1 || true)
  if [ -z "$JAR" ]; then
    JAR=$(ls -t build/java17/runtime.jar build/libs/legacyconnector-*-runtime-only.jar 2>/dev/null | head -n 1 || true)
  fi
fi
[ -n "$JAR" ] && [ -f "$JAR" ] || {
  echo "error: packaged jar not found; run ./gradlew bundleJar first" >&2
  exit 1
}

MC_VER=$(sed -nE 's/^minecraft_version=(.*)$/\1/p' gradle.properties | tr -d '\r')
FORGE_VER=$(sed -nE 's/^forge_version=(.*)$/\1/p' gradle.properties | tr -d '\r')
FORGE=""
for candidate in \
  "build/fg_cache/net/minecraftforge/forge/${MC_VER}-${FORGE_VER}/forge-${MC_VER}-${FORGE_VER}-srg.jar" \
  "$HOME/.gradle/caches/forge_gradle/minecraft_user_repo/net/minecraftforge/forge/${MC_VER}-${FORGE_VER}/forge-${MC_VER}-${FORGE_VER}-srg.jar"; do
  if [ -f "$candidate" ]; then
    FORGE="$candidate"
    break
  fi
done
[ -n "$FORGE" ] || {
  echo "error: forge-${MC_VER}-${FORGE_VER}-srg.jar not found; run ./gradlew bundleJar first" >&2
  exit 1
}

if [ ! -f build/classpath.txt ]; then
  env -u JDK_JAVA_OPTIONS bash ./gradlew writeCompileClasspath --console=plain >/dev/null
fi

OUT=build/check-mixins
rm -rf "$OUT"
mkdir -p "$OUT/unpacked"

if unzip -l "$JAR" 'META-INF/legacyconnector/runtime/*' >/dev/null 2>&1; then
  unzip -qo "$JAR" 'META-INF/legacyconnector/runtime/*' -d "$OUT/unpacked"
  CLASSES_DIR="$OUT/unpacked/META-INF/legacyconnector/runtime"
else
  unzip -qo "$JAR" -d "$OUT/unpacked"
  CLASSES_DIR="$OUT/unpacked"
fi

[ -f "$CLASSES_DIR/legacyconnector.refmap.json" ] || {
  echo "error: legacyconnector.refmap.json missing from $JAR" >&2
  exit 1
}
[ -f "$CLASSES_DIR/META-INF/legacyconnector/srg-members.tsv" ] || {
  echo "error: META-INF/legacyconnector/srg-members.tsv missing from $JAR" >&2
  exit 1
}

norm_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -m "$1"
  else
    printf '%s\n' "$1"
  fi
}

if grep -q ';' build/classpath.txt; then
  tr ';' '\n' < build/classpath.txt
else
  tr ':' '\n' < build/classpath.txt
fi | grep -vE 'net[/\\.]minecraftforge[/\\.]forge.*mapped_official' > "$OUT/cp.txt"
norm_path "$FORGE" > "$OUT/game.txt"

EXTRA_ARGS=(--ignore-missing-target-prefix dev/modding/legacyconnector/mixin/compat/)
case "$MODE" in
  baseline) EXTRA_ARGS+=(--baseline "$BASELINE") ;;
  update) EXTRA_ARGS+=(--update-baseline "$BASELINE") ;;
  raw) ;;
esac

env -u JDK_JAVA_OPTIONS "$JAVA" tools/MixinCheck.java \
  --refmap "$CLASSES_DIR/legacyconnector.refmap.json" \
  --members "$CLASSES_DIR/META-INF/legacyconnector/srg-members.tsv" \
  "${EXTRA_ARGS[@]}" \
  "$CLASSES_DIR" "$OUT/game.txt" "$OUT/cp.txt" "$CLASSES_DIR"
