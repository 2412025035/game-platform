#!/bin/sh
# =============================================================================
# dev-run.sh - start a service / process from the source tree
# (Linux, macOS, or Git Bash on Windows). dev-run.bat is the Windows twin;
# keep the two in step.
#
# It does three things and nothing else:
#   1. mvn compile <module>            (upstream modules come from target/classes)
#   2. mvn dependency:build-classpath  (cached under target/dev-run/)
#   3. java -cp "<module classes + deps>" <main class> <args...>
#
# Module target/classes directories are put BEFORE the dependency jars so a
# stale jar in the local repository cannot shadow the code being edited.
#
# Targets (run with no second argument to see the list):
#   mainserver        com.zyd.game.gameserver.ServerLauncher
#   crossserver       com.zyd.game.crossserver.CrossServerBootstrap
#   loginserver       com.zyd.game.loginserver.LoginApplication
#   gm                com.zyd.game.gm.GmApplication
#   warzone-publish   com.zyd.game.rpc.warzone.publish.WarZonePublishProcess
#   rpc-crossserver   com.zyd.game.rpc.crossserver.CrossServerProcess
#   engine-demo       com.zyd.game.engine.demo.RunEngine
#   windowbench       com.zyd.game.windowbench.tools.RunSingle
#   config-studio     com.zyd.game.config.export.ConfigStudioMain
#   proto-gen-web     com.zyd.game.tools.protogen.ProtoGenWebMain
#   sql-console       com.zyd.game.sql.console.SqlConsoleMain
#
# Usage:
#   ./scripts/dev-run.sh mainserver
#   ./scripts/dev-run.sh crossserver --config=config/crossserver.properties
#
# Environment (all optional): JAVA_HOME (preferred over PATH - PATH may be an
# older JDK; the classes target release 25).
# =============================================================================

set -u

usage() {
    echo "Usage: $0 <target> [args passed to the process...]" >&2
    echo "Targets: mainserver crossserver loginserver gm warzone-publish rpc-crossserver" >&2
    echo "         engine-demo windowbench config-studio proto-gen-web sql-console" >&2
    echo "  ./scripts/dev-run.sh mainserver" >&2
    echo "  ./scripts/dev-run.sh crossserver --config=config/crossserver.properties" >&2
}

APP=${1:-}
if [ -z "$APP" ]; then
    usage
    exit 2
fi
shift

case $APP in
    mainserver) MODULE=mainserver; MAIN=com.zyd.game.gameserver.ServerLauncher ;;
    crossserver) MODULE=crossserver; MAIN=com.zyd.game.crossserver.CrossServerBootstrap ;;
    loginserver) MODULE=loginserver; MAIN=com.zyd.game.loginserver.LoginApplication ;;
    gm) MODULE=gm; MAIN=com.zyd.game.gm.GmApplication ;;
    warzone-publish) MODULE=server-rpc; MAIN=com.zyd.game.rpc.warzone.publish.WarZonePublishProcess ;;
    rpc-crossserver) MODULE=server-rpc; MAIN=com.zyd.game.rpc.crossserver.CrossServerProcess ;;
    engine-demo) MODULE=engine-demo; MAIN=com.zyd.game.engine.demo.RunEngine ;;
    windowbench) MODULE=windowbench; MAIN=com.zyd.game.windowbench.tools.RunSingle ;;
    config-studio) MODULE=tools/config-export; MAIN=com.zyd.game.config.export.ConfigStudioMain ;;
    proto-gen-web) MODULE=tools/proto-gen; MAIN=com.zyd.game.tools.protogen.ProtoGenWebMain ;;
    sql-console) MODULE=tools/sql-console; MAIN=com.zyd.game.sql.console.SqlConsoleMain ;;
    *)
        usage
        exit 2
        ;;
esac

REPO=$(cd "$(dirname "$0")/.." && pwd -P)
cd "$REPO" || exit 3

if [ -n "${JAVA_HOME:-}" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA=java
fi

# Try -am first so uncommitted upstream changes are compiled from source
# (reactor resolves sibling modules to target/classes, not installed jars).
# Fall back to the module alone: -am also builds modules that are only TEST
# dependencies (crossserver's tests use mainserver), and one broken sibling
# must not block starting the target. Intermediate attempts go to a log so
# their errors do not scroll by when a later attempt succeeds.
echo "[dev-run] mvn compile $MODULE ..."
MVN_LOG="${TMPDIR:-/tmp}/dev-run-mvn-$$.log"
mvn -q -o -pl "$MODULE" -am compile -DskipTests > "$MVN_LOG" 2>&1 ||
    mvn -q -o -pl "$MODULE" compile -DskipTests >> "$MVN_LOG" 2>&1 ||
    mvn -q -pl "$MODULE" -am compile -DskipTests >> "$MVN_LOG" 2>&1 ||
    {
        if mvn -q -pl "$MODULE" compile -DskipTests; then
            rm -f "$MVN_LOG"
        else
            echo "[dev-run] 编译失败，前几次尝试的输出：" >&2
            cat "$MVN_LOG" >&2
            rm -f "$MVN_LOG"
            exit 1
        fi
    }
rm -f "$MVN_LOG"

# Classpath separator follows the platform java will use: Git Bash on Windows
# runs the Windows JVM, which wants ';' and Windows paths (drive colons would
# break a ':' split); everywhere else it is ':'.
case "$(uname -s)" in
    MINGW* | MSYS* | CYGWIN*) SEP=';' ;;
    *) SEP=':' ;;
esac

mkdir -p target/dev-run
# Absolute path on purpose: Maven resolves -Dmdep.outputFile relative to the
# MODULE basedir, not to the current directory.
CP_FILE="$REPO/target/dev-run/$APP-classpath.txt"
mvn -q -o -pl "$MODULE" dependency:build-classpath \
    "-Dmdep.outputFile=$CP_FILE" "-Dmdep.pathSeparator=$SEP" ||
    mvn -q -pl "$MODULE" dependency:build-classpath \
        "-Dmdep.outputFile=$CP_FILE" "-Dmdep.pathSeparator=$SEP" || exit 1

# Own module first, then every other compiled module (depth 2 covers
# top-level modules and tools/*), so edited classes win over installed jars.
MODULE_CP="$MODULE/target/classes"
for d in */target/classes */*/target/classes; do
    [ -d "$d" ] || continue
    [ "$d" = "$MODULE/target/classes" ] && continue
    MODULE_CP="$MODULE_CP$SEP$d"
done
CP="$MODULE_CP$SEP$(cat "$CP_FILE")"

# engine-demo: point the engine at the repo's own config and protocol artifacts.
# RunEngine has the same defaults, but the script knows the repo root for sure.
EXTRA_JAVA_ARGS=""
if [ "$APP" = "engine-demo" ]; then
    EXTRA_JAVA_ARGS="-Dcom.zyd.game.engine.configPath=classpath:config/ -Dcom.zyd.game.engine.workspaceConfigPath=$REPO/target/run-engine/workspace.yaml -Dcom.zyd.game.engine.protoDescSetPath=$REPO/proto -Dcom.zyd.game.engine.protoMappingPath=$REPO/proto"
fi

echo "[dev-run] java -cp <module classes + deps> $MAIN $*"
# shellcheck disable=SC2086  # EXTRA_JAVA_ARGS is a deliberately split "-D a -D b" list
exec "$JAVA" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
    $EXTRA_JAVA_ARGS -cp "$CP" "$MAIN" "$@"
