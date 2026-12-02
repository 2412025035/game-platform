#!/bin/bash
# GM 后端启动脚本（Linux）。bin/gm.bat 是 Windows 对应物，两者只差 shell 语法，改一处要改两处。
#
# 只做三件事：定位部署根 → 拼 JVM 选项 → 把参数原样转给 Spring Boot fat jar。
# 不在这里做参数解析/默认值填充：那些在 Java 与 application.yml 里（有测试、有文档），
# 写两份必然漂移。
#
# 用法：
#   bin/gm.sh                          # 用 conf/application.yml
#   bin/gm.sh --server.port=18000      # 命令行覆盖（优先级高于配置文件）
#
# 环境变量（都可选）：
#   JAVA_HOME      JDK 25（jar 的字节码是 release 25）
#   GM_JAVA_OPTS   额外 JVM 参数，默认 -Xms256m -Xmx1g
set -euo pipefail

# 部署根 = 本脚本所在目录的上一级。解开软链接，否则从别的目录做软链接调用会找错 gm.jar。
SELF="${BASH_SOURCE[0]}"
while [ -L "$SELF" ]; do
    LINK="$(readlink "$SELF")"
    case "$LINK" in
        /*) SELF="$LINK" ;;
        *)  SELF="$(dirname "$SELF")/$LINK" ;;
    esac
done
ROOT="$(cd "$(dirname "$SELF")/.." && pwd)"
cd "$ROOT"

if [ ! -f gm.jar ]; then
    echo "错误：$ROOT/gm.jar 不存在（请从解压后的部署包运行本脚本）" >&2
    exit 3
fi
if [ ! -f conf/application.yml ]; then
    echo "错误：conf/application.yml 不存在。先初始化：bin/gm-tool.sh init --password=CHANGE_ME" >&2
    exit 4
fi

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA="java"
fi

# 故意不加引号：GM_JAVA_OPTS 里是多个 JVM 参数，需要按空格拆开。
JAVA_OPTS="${GM_JAVA_OPTS:--Xms256m -Xmx1g}"

# 中文日志要显式指定控制台流编码：JEP 400 只把 file.encoding 默认成 UTF-8，控制台流仍看平台。
exec "$JAVA" $JAVA_OPTS \
    -Dfile.encoding=UTF-8 \
    -Dstdout.encoding=UTF-8 \
    -Dstderr.encoding=UTF-8 \
    -jar gm.jar \
    --spring.config.additional-location=file:conf/ \
    "$@"
