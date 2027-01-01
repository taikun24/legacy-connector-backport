#!/usr/bin/env bash
# server-test.sh [JAR]: starts a dedicated server of Forge 1.20.1 (run-server, outside the development environment) with the built jar and the upstream
# test mod, with the system properties of upstream's runServerSubTest. Says whether the three self tests passed and prints the results of the others;
# the log is run-server/logs/latest.log. MODS="JAR..." adds mods, KEEP=1 keeps the world in run-server/worlds.
cd "$(dirname "$0")/.." || exit 1
JAR=${1:-$(ls -t build/dist/legacyconnector-forge-*.jar | head -1)}
if [ -n "${JAVA17:-}" ]; then
  JAVA="$JAVA17/bin/java"
elif [ -x /usr/lib/jvm/temurin-17-jdk-amd64/bin/java ]; then
  JAVA=/usr/lib/jvm/temurin-17-jdk-amd64/bin/java
elif [ -x /usr/lib/jvm/java-17-openjdk-amd64/bin/java ]; then
  JAVA=/usr/lib/jvm/java-17-openjdk-amd64/bin/java
else
  JAVA="/c/Program Files/Java/jdk-17/bin/java"
fi
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) ARGS_FILE="win_args.txt" ;;
  *) ARGS_FILE="unix_args.txt" ;;
esac
ARGS=$(ls run-server/libraries/net/minecraftforge/forge/*/"$ARGS_FILE" 2>/dev/null | head -1)
[ -n "$ARGS" ] || { echo "run-server has no Forge server: java -jar forge-1.20.1-47.4.10-installer.jar --installServer run-server"; exit 1; }
[ -f run-server/eula.txt ] || { echo "run-server/eula.txt is missing"; exit 1; }
rm -rf run-server/mods run-server/logs/latest.log run-server/crash-reports; mkdir -p run-server/mods run-server/worlds
cp "$JAR" testmods/build/libs/LegacyTest-1.0-1.7.10.jar $MODS run-server/mods/ || exit 1
# a new world each time: the test counts the ore placed in newly generated chunks
WORLD=worlds/test-$(date +%s)
(cd run-server && timeout "${LIMIT:-300}" env -u JDK_JAVA_OPTIONS "$JAVA" -Xmx3g -Dlegacyconnector.entitySelfTest=true -Dlegacyconnector.assetsSelfTest=true \
    -Dlegacyconnector.autostopTicks="${TICKS:-700}" -Dlegacyconnector.autostopSprint=true -Dfile.encoding=UTF-8 "@${ARGS#run-server/}" nogui --universe "$WORLD" --port 0 > logs-console.txt 2>&1 < /dev/null)
echo "server ended with $?"
[ -n "$KEEP" ] || rm -rf "run-server/$WORLD"
FAIL=0
for LABEL in "LegacyTest SUMMARY" "LegacyTestSwap SUMMARY" "SILENT FAILURE CHECKS"; do
  LINE=$(grep -F "$LABEL:" run-server/logs/latest.log | grep -E "passed, [0-9]+ failed" | tail -1); echo "${LINE:-$LABEL: nothing in the log}"
  echo "$LINE" | grep -qE ": [1-9][0-9]* passed, 0 failed\s*$" || FAIL=1
done
grep -E "SELF TEST[^:]*:|SILENT FAILURE CHECK FAILED" run-server/logs/latest.log | sed 's/^\[[^]]*\] //' | cut -c1-400
exit $FAIL
