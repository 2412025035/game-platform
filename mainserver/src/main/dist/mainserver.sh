#!/bin/sh
# =============================================================================
# mainserver 启动脚本（Linux）。与 mainserver.bat 一一对应，只有 shell 语法不同。
#
# 两者都只做三件事：定位部署根 -> 拼 -D 列表 -> 把剩下的参数原样交给
# com.zyd.game.gameserver.ServerLauncher。**脚本里不做任何文本改写** ——
# 参数解析与默认值都在 Java 里（有用例守着），而会改写文本的脚本迟早会静默改坏一个文件。
#
# 用法：
#   ./mainserver.sh                        启动（只有一个引擎）
#
# 其它参数原样转给 ServerLauncher，在那里被忽略。
# 回滚是「用旧部署」（原 jar + msadmin.bat，一个字都没改），不是加参数；
# 见 mainserver/docs/own-engine-deployment.md §6。
#
# 环境变量（都可选）：
#   JAVA_HOME         JDK 25。编译目标是 release 25，JDK 11 加载不了，报错还看不出是版本问题。
#   MS_HOME           部署根，缺省 = 本脚本所在目录。
#   MS_WORKSPACE      config\ 下的工作区目录名，缺省为空 = 直接用 config\。
#   MS_ENGINE_CONFIG  自有引擎的 yaml 目录，缺省 = 业务配置目录（实际部署里两者通常在一起）。
#   MS_PROTO_ROOT     含 proto_desc_set/ 与 proto_mapping/ 的目录，缺省 = <root>/proto。
#   MS_JAVA_OPTS      额外 JVM 参数，缺省 = -Xms512m -Xmx2g。
#
# 目录布局、每个 -D 的含义与失败现象：mainserver/docs/own-engine-deployment.md
# =============================================================================

set -u

# 从 Windows 拷过去时文件通常没有执行位：先 chmod +x mainserver.sh（或 chmod +x 后提交进版本库）。

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
ROOT=${MS_HOME:-$SCRIPT_DIR}
cd "$ROOT" || exit 3

if [ -n "${JAVA_HOME:-}" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA=java
fi

if [ ! -d bin ]; then
    echo "Error: $ROOT/bin 不存在。部署根必须有 bin/（mainserver 的 jar 或 classes）与 lib/（依赖）。" >&2
    exit 3
fi
if [ ! -d lib ]; then
    echo "Error: $ROOT/lib 不存在。布局见 mainserver/docs/own-engine-deployment.md。" >&2
    exit 3
fi

# 业务配置：msConfig.xml + msWorkspaceConfig.xml（+ log4j2.xml）。
# 路径**不带结尾斜杠**：带结尾斜杠的值在 Windows 上会让反斜杠转义引号（.bat 那边实测踩过），
# 这里保持两边同一套规则，免得以后有人照 .sh 写 .bat。
CFG="$ROOT/config"
if [ -n "${MS_WORKSPACE:-}" ]; then
    CFG="$ROOT/config/$MS_WORKSPACE"
fi

# 引擎配置：那套 yaml。缺省与业务配置同目录（自有引擎的部署通常把两者放一起）。
ECFG=${MS_ENGINE_CONFIG:-$CFG}

PROTO=${MS_PROTO_ROOT:-$ROOT/proto}

JAVA_OPTS=${MS_JAVA_OPTS:--Xms512m -Xmx2g}

# com.zyd.game.engine.* 由引擎读。只设一组的表现是「引擎起来了、业务读不到配置」（或反之），
# 而报错落在**另一个**模块里。细节见 own-engine-deployment.md 第 4 节。
# shellcheck disable=SC2086
exec "$JAVA" $JAVA_OPTS \
    -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
    -Dlog4j.configurationFile="$CFG/log4j2.xml" \
    -Dcom.zyd.game.mainserver.configPath="$CFG" \
    -Dcom.zyd.game.mainserver.workspaceConfigPath="$CFG" \
    -Dcom.zyd.game.engine.configPath="$ECFG" \
    -Dcom.zyd.game.engine.workspaceConfigPath="$ECFG/workspace.yaml" \
    -Dcom.zyd.game.engine.protoDescSetPath="$PROTO/proto_desc_set" \
    -Dcom.zyd.game.engine.protoMappingPath="$PROTO/proto_mapping" \
    -Djava.library.path="$ROOT/native_library" \
    -cp "bin:lib/*" \
    com.zyd.game.gameserver.ServerLauncher "$@"
