#!/bin/bash
# GM 部署工具（Linux）。bin/gm-tool.bat 是 Windows 对应物，两者只差 shell 语法。
#
# 工具本体在 Java（com.zyd.game.gm.tools.GmDeploy，有用例）；本脚本只定位部署根并转交参数。
#
# 用法：
#   bin/gm-tool.sh init --password=你的口令
#   bin/gm-tool.sh init --password-hash="{bcrypt}..." --operator=ops
#   bin/gm-tool.sh hash 你的口令
#   bin/gm-tool.sh check
#
# init   写 conf/application.yml（已存在时拒绝覆盖，除非加 --force）
# hash   生成 gm.security.operators[*].password 的 {bcrypt} 摘要
# check  检查部署布局（gm.jar / conf/application.yml / web）并打印清单
set -euo pipefail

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

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA="java"
fi

exec "$JAVA" \
    -Dloader.main=com.zyd.game.gm.tools.GmDeploy \
    -cp gm.jar \
    org.springframework.boot.loader.launch.PropertiesLauncher \
    "$@"
