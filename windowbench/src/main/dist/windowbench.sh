#!/bin/bash
# windowbench 启动脚本（Linux）。
#
# 只做三件事：定位自己所在的发行根 → 拼出 classpath → 把参数原样转给入口类。
# 刻意不在这里做任何"参数解析/默认值填充"：那些逻辑在 Java 里（有用法说明、有单测），
# 写两份必然漂移（例如这里补了默认端口、Java 那边没补，两边行为就不一样了）。
#
# 用法：
#   ./windowbench.sh fleet --script=sworn-ready --players=10 --duration=20 --host=<ip> --port=<port> --zone=<id>
#   ./windowbench.sh fleet --dry-run
#   ./windowbench.sh advise --targets=targets/example-modules.xml
#   ./windowbench.sh single sweep --io=10
#
# 入口类对应关系（与 Java 侧一致，不在这里加分支）：
#   fleet    -> com.zyd.game.windowbench.cli.FleetMain
#   single   -> com.zyd.game.windowbench.cli.SingleRunMain
#   scenario -> com.zyd.game.windowbench.cli.ScenarioMain
#
# 想直接调 Java（不经过本脚本）也可以，脚本拼出来的命令就是：
#   java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "bin:lib/*" <入口类> <参数...>

set -euo pipefail

# 发行根 = 本脚本所在目录。用 readlink 解开软链接，否则从别的目录做软链接调用会找错 bin/lib。
SELF="${BASH_SOURCE[0]}"
while [ -L "$SELF" ]; do
    LINK="$(readlink "$SELF")"
    case "$LINK" in
        /*) SELF="$LINK" ;;
        *)  SELF="$(dirname "$SELF")/$LINK" ;;
    esac
done
ROOT="$(cd "$(dirname "$SELF")" && pwd)"
cd "$ROOT"

if [ "$#" -lt 1 ]; then
    echo "用法: $0 <fleet|single|scenario> [参数...]" >&2
    echo "例：  $0 fleet --script=sworn-ready --players=10 --duration=20 --host=10.0.0.5 --port=9100 --zone=1" >&2
    exit 2
fi

MODE="$1"
shift

case "$MODE" in
    fleet)    MAIN="com.zyd.game.windowbench.cli.FleetMain" ;;
    single)   MAIN="com.zyd.game.windowbench.cli.SingleRunMain" ;;
    scenario) MAIN="com.zyd.game.windowbench.cli.ScenarioMain" ;;
    -h|--help|help)
        echo "用法: $0 <fleet|single|scenario> [参数...]"
        echo "每个子命令的完整参数说明：$0 <子命令> --help"
        exit 0
        ;;
    *)
        echo "未知模式 '$MODE'（只支持 fleet / single / scenario）" >&2
        exit 2
        ;;
esac

# JAVA_HOME 优先；没设就退到 PATH 上的 java。
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA="java"
fi

# 中文报告要显式指定控制台流编码：JEP 400 只把 file.encoding 默认成 UTF-8，控制台流仍看平台。
# 这两条与 BenchExecutor 给子进程传的一致，否则父进程报告正常、子进程那几行乱码。
exec "$JAVA" \
    -Dstdout.encoding=UTF-8 \
    -Dstderr.encoding=UTF-8 \
    -Duser.language=en \
    -Duser.country=US \
    -cp "bin:lib/*" \
    "$MAIN" "$@"
