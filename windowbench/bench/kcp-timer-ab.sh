#!/usr/bin/env bash
#
# 历史脚本（2026-12-27 起）：KCP 定时器模式开关与 full-scan 分支已删除，
# 本脚本不可复现原 A/B，仅保留作历史参考；说明见 archive/module-docs/windowbench/06-kcp-timer-ab.md。
#
# KCP 定时器 A/B：按需调度 vs 每 10ms 全量扫描。
#
# 用途：回答"把 KCP 推进从全量扫描改成按需调度，到底有没有让延迟变差"。
# 做法：同一份代码、同一台机器、只切一个系统属性，交替跑 A/B 两臂，
#       让"时段漂移"（越跑越热/越跑越卡）在两臂上均摊。
#
# 判据与读法见 archive/module-docs/windowbench/06-kcp-timer-ab.md，**先读它再跑**。
#
# 用法：
#   ./kcp-timer-ab.sh                    # 2000 连接 / 每臂 2 轮 / 每轮 30s
#   ./kcp-timer-ab.sh --conns=10000 --rounds=3 --seconds=60
#   ./kcp-timer-ab.sh --skip-build       # 已经 mvn install 过，跳过构建
#   ./kcp-timer-ab.sh --dry-run          # 只打印将要执行的命令
#
# 前提（脚本会检查大部分）：
#   1. JDK 21+（本仓库编译目标 25，运行至少 21）；
#   2. 仓库能编译：game-platform/pom.xml 的 reactor 完整；
#   3. 压测期间这台机器**别干别的** —— p99 是尾部延迟，一次 IDEA 索引就能把它推高一个数量级。
#
set -euo pipefail

CONNS=2000
ROUNDS=2
SECONDS_PER_ROUND=30
WARMUP=5
SKIP_BUILD=0
DRY_RUN=0
REPO=""
TIMEOUT_MS=3000
CLAIM_TIMEOUT_MS=0
PAYLOAD=64

for arg in "$@"; do
  case "$arg" in
    --conns=*) CONNS="${arg#*=}" ;;
    --rounds=*) ROUNDS="${arg#*=}" ;;
    --seconds=*) SECONDS_PER_ROUND="${arg#*=}" ;;
    --warmup=*) WARMUP="${arg#*=}" ;;
    --skip-build) SKIP_BUILD=1 ;;
    --dry-run) DRY_RUN=1 ;;
    --repo=*) REPO="${arg#*=}" ;;
    # 单次往返超时。KCP 会重传，所以窗口里偶尔的长尾是正常的；但**失败率高**说明
    # 是环境撑不住（建连/认领超时），不是定时器差异 —— 先调大它再判断。
    --timeout=*) TIMEOUT_MS="${arg#*=}" ;;
    # UDP/KCP 的认领凭证 TTL（毫秒）。默认 5s，在 WSL/慢文件系统上建连 + 认领会超，
    # 现象是 `认领：EXPIRED N 次` 且失败率飙升。给它调大是压测环境的常规操作。
    --claim-timeout-ms=*) CLAIM_TIMEOUT_MS="${arg#*=}" ;;
    --payload=*) PAYLOAD="${arg#*=}" ;;
    -h|--help) sed -n '2,33p' "$0"; exit 0 ;;
    *) echo "未知参数：$arg（用 --help 看用法）" >&2; exit 2 ;;
  esac
done

# Maven 本地仓库：WSL/Linux 上如果不指定，会去 ~/.m2 —— 那里通常没有 com.zyd.game:* 的自有模块，
# 于是报 "Could not find artifact com.zyd.game:actor-virtual"（实测）。两种解法：
#   ① 先 mvn -pl <全部模块> install（装进 ~/.m2）；
#   ② 用 --repo 指向一个已装好的仓库（WSL 可以直接复用 Windows 的：/mnt/g/apache-maven-3.9.9/repository）。
MVN_ARGS=(-B)
if [ -n "$REPO" ]; then
  MVN_ARGS+=("-Dmaven.repo.local=$REPO")
  echo "  本地仓库   : $REPO"
fi

# 脚本在 game-platform/windowbench/bench/ 下 → game-platform 目录是上两级
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PLATFORM_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
WB_DIR="$PLATFORM_DIR/windowbench"
MAIN_CLASS="com.zyd.game.windowbench.tools.RunOwnEngineBaseline"

echo "== KCP 定时器 A/B =="
echo "  game-platform  : $PLATFORM_DIR"
echo "  conns     : $CONNS"
echo "  rounds/臂 : $ROUNDS"
echo "  每轮      : ${SECONDS_PER_ROUND}s（预热 ${WARMUP}s）"
echo "  往返超时  : ${TIMEOUT_MS}ms   认领 TTL: $([ "$CLAIM_TIMEOUT_MS" -gt 0 ] && echo "${CLAIM_TIMEOUT_MS}ms" || echo "引擎默认")"
echo "  payload   : ${PAYLOAD}B"
echo

command -v java >/dev/null || { echo "找不到 java（先设置 JAVA_HOME/PATH）" >&2; exit 1; }
command -v mvn  >/dev/null || { echo "找不到 mvn" >&2; exit 1; }
echo "java: $(java -version 2>&1 | head -1)"

if [ "$SKIP_BUILD" -eq 0 ]; then
  echo
  echo "-- 1/3 构建 engine（压测端依赖它）--"
  (cd "$PLATFORM_DIR" && mvn "${MVN_ARGS[@]}" -q -pl engine,engine-api install -DskipTests)
  echo "-- 2/3 编译 windowbench 测试源集 --"
  (cd "$PLATFORM_DIR" && mvn "${MVN_ARGS[@]}" -q -pl windowbench test-compile)
else
  echo "（--skip-build：跳过构建）"
fi

echo "-- 3/3 生成 test classpath --"
CP_FILE="$WB_DIR/target/cp-test.txt"
(cd "$PLATFORM_DIR" && mvn "${MVN_ARGS[@]}" -q -pl windowbench \
  org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath \
  "-Dmdep.outputFile=$CP_FILE")
CP="$WB_DIR/target/test-classes:$WB_DIR/target/classes:$(cat "$CP_FILE")"

OUT_DIR="$WB_DIR/results/$(date +%Y%m%d-%H%M%S)-kcp-timer-ab"
mkdir -p "$OUT_DIR"
echo "结果目录：$OUT_DIR"

# 交替跑：A B A B ...（不是 A A B B）—— 时段漂移在两臂上均摊。
# A = full-scan（改造前）/ B = scheduled（现在）。
run_one() {
  local mode="$1" round="$2" label="$3"
  local log="$OUT_DIR/${label}-r${round}.log"
  local -a cmd=(java
    "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8"
    "-Dcom.zyd.game.engine.kcp.timerMode=${mode}"
    -cp "$CP" "$MAIN_CLASS"
    --transport=kcp --mode=pingpong
    --conns="$CONNS" --duration="$SECONDS_PER_ROUND" --warmup="$WARMUP" --repeat=1
    --timeout="$TIMEOUT_MS" --payload="$PAYLOAD")
  if [ "$CLAIM_TIMEOUT_MS" -gt 0 ]; then
    cmd+=(--claim-timeout-ms="$CLAIM_TIMEOUT_MS")
  fi
  echo
  echo ">>> [$label 第 $round 轮] timerMode=$mode"
  if [ "$DRY_RUN" -eq 1 ]; then
    printf '    %q ' "${cmd[@]}"; echo
    return 0
  fi
  "${cmd[@]}" 2>&1 | tee "$log"
}

for round in $(seq 1 "$ROUNDS"); do
  run_one "full-scan" "$round" "A-fullscan"
  run_one "scheduled" "$round" "B-scheduled"
done

echo
echo "== 完成 =="
echo "结果：$OUT_DIR"
echo "下一步：按 archive/module-docs/windowbench/06-kcp-timer-ab.md 的「读法」比较两臂的 p99 与吞吐；"
echo "       然后把整个结果目录归档到 platform-results/<时间戳>-kcp-timer-ab/。"
