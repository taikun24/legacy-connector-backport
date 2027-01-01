#!/usr/bin/env bash
# smoke-test.sh [--self-test] [--no-testmod] [JAR]:
# Headless Forge 1.20.1 dedicated server startup smoke check for upstream-sync verification.
# Auto-installs Forge into run-smoke/ on first run, boots the packaged legacyconnector-forge-*.jar
# with LegacyTest-1.0-1.7.10.jar (outside dev: real SRG names, ModLauncher, Mixin 0.8.5), verifies
# clean startup with zero Mixin/FML fatal errors, and exits cleanly via autostopTicks.
set -euo pipefail
cd "$(dirname "$0")/.."

SELF_TEST=${SELF_TEST:-0}
WITH_TESTMOD=${WITH_TESTMOD:-1}
JAR=""
while [ $# -gt 0 ]; do
  case "$1" in
    --self-test) SELF_TEST=1; WITH_TESTMOD=1 ;;
    --no-testmod) WITH_TESTMOD=0 ;;
    -h|--help)
      echo "Usage: tools/smoke-test.sh [--self-test] [--no-testmod] [JAR]"
      echo "Env: SMOKE_DIR=run-smoke JAVA17=... HEAP=2g TICKS=20 LIMIT=180 MODS=\"...\" KEEP=0"
      exit 0
      ;;
    *) JAR="$1" ;;
  esac
  shift
done

java17_ok() {
  local bin="$1"
  [ -x "$bin" ] || return 1
  local ver
  ver=$(env -u JDK_JAVA_OPTIONS "$bin" -version 2>&1 | head -n 1 | sed -nE 's/.*version "([0-9]+).*/\1/p')
  [ "$ver" = "17" ]
}

find_java17() {
  for env_var in JAVA17 JAVA_HOME; do
    local dir="${!env_var:-}"
    if [ -n "$dir" ]; then
      for bin in "$dir/bin/java" "$dir/bin/java.exe"; do
        if java17_ok "$bin"; then echo "$bin"; return 0; fi
      done
    fi
  done
  for bin in \
    /usr/lib/jvm/temurin-17-jdk-amd64/bin/java \
    /usr/lib/jvm/java-17-openjdk-amd64/bin/java \
    "/c/Program Files/Java/jdk-17/bin/java.exe" \
    "$(command -v java 2>/dev/null || true)"; do
    if [ -n "$bin" ] && java17_ok "$bin"; then echo "$bin"; return 0; fi
  done
  return 1
}

JAVA=$(find_java17) || {
  echo "error: Java 17 is required to run Forge 1.20.1 server (set JAVA17)" >&2
  exit 1
}

if [ -z "$JAR" ]; then
  JAR=$(ls -t build/dist/legacyconnector-forge-*.jar 2>/dev/null | head -n 1 || true)
fi
[ -n "$JAR" ] && [ -f "$JAR" ] || {
  echo "error: packaged jar not found; run ./gradlew bundleJar first" >&2
  exit 1
}

MC_VER=$(sed -nE 's/^minecraft_version=(.*)$/\1/p' gradle.properties | tr -d '\r')
FORGE_VER=$(sed -nE 's/^forge_version=(.*)$/\1/p' gradle.properties | tr -d '\r')
SMOKE_DIR=${SMOKE_DIR:-run-smoke}

if [ -d "$SMOKE_DIR" ] && [ ! -f "$SMOKE_DIR/.smoke-managed" ]; then
  if ! SMOKE_ENTRIES=$(ls -A "$SMOKE_DIR" 2>/dev/null) || [ -n "$SMOKE_ENTRIES" ]; then
    echo "error: $SMOKE_DIR exists and was not initialized by smoke-test.sh; refusing to overwrite mods/logs. Use a dedicated SMOKE_DIR." >&2
    exit 1
  fi
fi
mkdir -p "$SMOKE_DIR"
: > "$SMOKE_DIR/.smoke-managed"

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) ARGS_NAME="win_args.txt" ;;
  *) ARGS_NAME="unix_args.txt" ;;
esac
ARGS_REL="libraries/net/minecraftforge/forge/${MC_VER}-${FORGE_VER}/${ARGS_NAME}"

if [ ! -f "$SMOKE_DIR/$ARGS_REL" ]; then
  echo "Installing Forge ${MC_VER}-${FORGE_VER} dedicated server into ${SMOKE_DIR}/ ..."
  mkdir -p build/tmp "$SMOKE_DIR"
  INSTALLER="build/tmp/forge-${MC_VER}-${FORGE_VER}-installer.jar"
  if [ ! -f "$INSTALLER" ]; then
    URL="https://maven.minecraftforge.net/net/minecraftforge/forge/${MC_VER}-${FORGE_VER}/forge-${MC_VER}-${FORGE_VER}-installer.jar"
    curl -fsSL "$URL" -o "$INSTALLER.tmp"
    mv "$INSTALLER.tmp" "$INSTALLER"
  fi
  env -u JDK_JAVA_OPTIONS "$JAVA" -jar "$INSTALLER" --installServer "$SMOKE_DIR" >/dev/null
  [ -f "$SMOKE_DIR/$ARGS_REL" ] || {
    echo "error: Forge server install did not produce $SMOKE_DIR/$ARGS_REL" >&2
    exit 1
  }
fi

printf 'eula=true\n' > "$SMOKE_DIR/eula.txt"
LEVEL_TYPE=flat
if [ "$SELF_TEST" = "1" ]; then
  LEVEL_TYPE=normal # it counts the ore placed in newly generated chunks
fi
if [ ! -f "$SMOKE_DIR/server.properties" ]; then
  cat > "$SMOKE_DIR/server.properties" <<EOF
server-ip=127.0.0.1
online-mode=false
enable-status=false
spawn-protection=0
max-tick-time=-1
EOF
fi
# on every run: the file stays from the last one, which may have been of the other kind
sed -i.bak '/^level-type=/d' "$SMOKE_DIR/server.properties"
rm -f "$SMOKE_DIR/server.properties.bak"
printf '%s\n' "level-type=minecraft\\:$LEVEL_TYPE" >> "$SMOKE_DIR/server.properties"

rm -rf "$SMOKE_DIR/mods" "$SMOKE_DIR/logs/latest.log" "$SMOKE_DIR/crash-reports" "$SMOKE_DIR/logs-console.txt"
mkdir -p "$SMOKE_DIR/mods" "$SMOKE_DIR/worlds"
cp "$JAR" "$SMOKE_DIR/mods/"

if [ "$WITH_TESTMOD" = "1" ]; then
  TESTMOD="testmods/build/libs/LegacyTest-1.0-1.7.10.jar"
  if [ ! -f "$TESTMOD" ]; then
    env -u JDK_JAVA_OPTIONS bash ./gradlew :testmods:legacy1710Jar --console=plain >/dev/null
  fi
  cp "$TESTMOD" "$SMOKE_DIR/mods/"
fi

if [ -n "${MODS:-}" ]; then
  # shellcheck disable=SC2086
  cp $MODS "$SMOKE_DIR/mods/"
fi

EXTRA_PROPS=()
DEFAULT_TICKS=20
if [ "$SELF_TEST" = "1" ]; then
  EXTRA_PROPS+=(-Dlegacyconnector.entitySelfTest=true -Dlegacyconnector.assetsSelfTest=true)
  DEFAULT_TICKS=700
fi

run_with_timeout() {
  local limit="$1"
  shift
  if command -v timeout >/dev/null 2>&1; then
    timeout "$limit" "$@"
    return $?
  elif command -v gtimeout >/dev/null 2>&1; then
    gtimeout "$limit" "$@"
    return $?
  fi
  "$@" &
  local pid=$!
  (
    sleep "$limit"
    kill -TERM "$pid" 2>/dev/null || true
    sleep 5
    kill -KILL "$pid" 2>/dev/null || true
  ) &
  local watcher=$!
  local rc=0
  wait "$pid" || rc=$?
  kill "$watcher" 2>/dev/null || true
  wait "$watcher" 2>/dev/null || true
  return "$rc"
}

WORLD="worlds/smoke-$(date +%s)"
set +e
(
  cd "$SMOKE_DIR"
  run_with_timeout "${LIMIT:-180}" env -u JDK_JAVA_OPTIONS "$JAVA" \
    "-Xmx${HEAP:-2g}" \
    "${EXTRA_PROPS[@]}" \
    "-Dlegacyconnector.autostopTicks=${TICKS:-$DEFAULT_TICKS}" \
    -Dlegacyconnector.autostopSprint=true \
    -Dfile.encoding=UTF-8 \
    "@${ARGS_REL}" nogui --universe "$WORLD" --port 0 \
    > logs-console.txt 2>&1 < /dev/null
)
RC=$?
set -e

[ "${KEEP:-0}" = "1" ] || rm -rf "$SMOKE_DIR/$WORLD"

FAIL=0
LOG="$SMOKE_DIR/logs/latest.log"
CONSOLE="$SMOKE_DIR/logs-console.txt"

if [ "$RC" -ne 0 ]; then
  echo "smoke-test: FAILED (server exited with code $RC; see $CONSOLE and $LOG)" >&2
  FAIL=1
fi

if [ -d "$SMOKE_DIR/crash-reports" ] && [ -n "$(ls -A "$SMOKE_DIR/crash-reports" 2>/dev/null || true)" ]; then
  echo "smoke-test: FAILED (crash report generated in $SMOKE_DIR/crash-reports)" >&2
  FAIL=1
fi

if [ ! -f "$LOG" ]; then
  echo "smoke-test: FAILED ($LOG was not created)" >&2
  FAIL=1
else
  if ! grep -q "Done (" "$LOG"; then
    echo "smoke-test: FAILED (server did not reach 'Done (' in $LOG)" >&2
    FAIL=1
  fi
  if ! grep -qi "legacyconnector" "$LOG"; then
    echo "smoke-test: FAILED (legacyconnector did not appear in $LOG)" >&2
    FAIL=1
  fi
  FATAL_PATTERN='MixinApplyError|InvalidMixinException|MixinTransformerError|Critical injection failure|FatalMixinError|ModLoadingException|Failed to load mod|Unable to locate obfuscation mapping'
  if grep -E "$FATAL_PATTERN" "$LOG" "$CONSOLE" >/dev/null 2>&1; then
    echo "smoke-test: FAILED (fatal Mixin/FML error detected):" >&2
    grep -En "$FATAL_PATTERN" "$LOG" "$CONSOLE" | head -n 20 >&2
    FAIL=1
  fi
  if [ "$SELF_TEST" = "1" ]; then
    for LABEL in "LegacyTest SUMMARY" "LegacyTestSwap SUMMARY" "SILENT FAILURE CHECKS"; do
      LINE=$(grep -F "$LABEL:" "$LOG" | grep -E "passed, [0-9]+ failed" | tail -n 1 || true)
      echo "${LINE:-$LABEL: nothing in the log}"
      echo "$LINE" | grep -qE ": [1-9][0-9]* passed, 0 failed[[:space:]]*$" || FAIL=1
    done
  fi
fi

if [ "$FAIL" -ne 0 ]; then
  exit 1
fi

echo "smoke-test: OK (Forge ${MC_VER}-${FORGE_VER} booted cleanly with $(basename "$JAR") and auto-stopped after ${TICKS:-$DEFAULT_TICKS} ticks)"
