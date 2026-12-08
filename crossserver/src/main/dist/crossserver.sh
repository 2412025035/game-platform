#!/bin/sh
# =============================================================================
# crossserver 启动脚本（Linux）。与 crossserver.bat 一一对应，只有 shell 语法不同。
#
# 只做三件事：定位部署根 -> 选出配置 -> 把参数原样交给
# com.zyd.game.crossserver.CrossServerBootstrap。脚本里**不做任何文本改写**：
# 参数解析、默认值与校验都在 Java 里（有用例守着）。
#
# 用法：
#   ./crossserver.sh                        用 config/crossserver.properties 启动
#   ./crossserver.sh --seconds=30           冒烟：跑 30 秒自行关闭
#   CROSS_CONFIG=/etc/cross/cross-1.properties ./crossserver.sh
#
# 环境变量（都可选）：
#   JAVA_HOME       JDK 25。编译目标是 release 25，JDK 11 加载不了。
#   CROSS_HOME      部署根，缺省 = 本脚本所在目录。
#   CROSS_CONFIG    配置文件路径，缺省 = <root>/config/crossserver.properties。
#   CROSS_JAVA_OPTS 额外 JVM 参数，缺省 = -Xms512m -Xmx1g。
#
# 目录布局与配置键：crossserver/README.md
# =============================================================================

set -u

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
ROOT=${CROSS_HOME:-$SCRIPT_DIR}
cd "$ROOT" || exit 3

if [ -n "${JAVA_HOME:-}" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA=java
fi

if [ ! -d bin ] && [ ! -f crossserver.jar ]; then
    echo "Error: $ROOT 下没有 bin/ 或 crossserver.jar。部署根必须有可执行类与 lib/（依赖）。" >&2
    exit 3
fi
if [ ! -d lib ]; then
    echo "Error: $ROOT/lib 不存在。依赖 jar 必须随包发出（玩法 jar 也放 lib/）。" >&2
    exit 3
fi

CONFIG=${CROSS_CONFIG:-$ROOT/config/crossserver.properties}
if [ ! -f "$CONFIG" ]; then
    echo "Error: 找不到配置文件 $CONFIG（见 crossserver/README.md 的键表）。" >&2
    exit 3
fi

JAVA_OPTS=${CROSS_JAVA_OPTS:--Xms512m -Xmx1g}
CP="$ROOT/bin:$ROOT/lib/*${CROSS_CLASSPATH:+:$CROSS_CLASSPATH}"

# exec：让 JVM 直接接管 PID，SIGTERM 才会走 JVM 的关闭钩子（先停巡检再刷库）。
# 套一层 sh 而不 exec 的话，杀脚本只杀掉 sh，JVM 继续跑并继续持有租约。
exec "$JAVA" $JAVA_OPTS \
    -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
    -cp "$CP" \
    com.zyd.game.crossserver.CrossServerBootstrap --config="$CONFIG" "$@"
