package com.zyd.game.gameserver.zone.placement;

import java.util.Map;
import java.util.function.Function;

/**
 * <b>归属/路由的可读报告</b>：同一份数据两种形状 —— 管理命令用<b>多行</b>（人读全量），
 * 周期日志用<b>单行 logfmt</b>（机器采集 + 值班扫一眼）。
 *
 * <p><b>为什么单独成类</b>：报告要能被用例直接断言（不依赖 {@code UserService} / {@code ZoneService}
 * 单例），也要能同时服务「GM 敲命令看一次」与「周期日志留一条」。把拼接写在
 * {@code AdminHandler} 里会让这两条路径各写一份，格式必然漂移。
 *
 * <p><b>为什么两种形状</b>：多行报告只有第一行带时间戳与级别，进日志后其余行是裸文本，
 * 按行采集（{@code tail} / {@code grep} / Filebeat / Loki）既无法定位也无法聚合；所以
 * 周期日志必须是<b>一条记录一行</b>（{@link #summary}），全量可读报告只给管理命令（{@link #describe}）。
 *
 * <p><b>为什么机器格式是 logfmt 而不是「随便的 key:value」</b>：监控大盘要按字段做
 * 求和 / 分位 / 分组（例如「每 5 分钟非 ACTIVE 单元数的最大值」），它靠的是<b>可切词的
 * 键值对</b>。logfmt（空格分隔的 {@code key=value}）是 Loki / Filebeat / Vector / awk
 * 都能直接切的标准形状；冒号分隔、逗号分隔、方括号嵌套各自需要一套自定义正则，越用越散。
 * 因此机器格式的值里<b>不允许出现空格与 {@code =}</b>，多值字段用 {@code :} 与 {@code ,}
 * 在值内部编码（见 {@link #summary} 的 {@code placement.detail}）。
 *
 * <p><b>读法</b>：
 * <ul>
 *   <li>{@code placement.ageMs} 持续增大 = 刷新停了或控制面连不上，先看 {@code refreshFailure}；</li>
 *   <li>{@code deniedNotOwner} 大于 0 = 路由指向了已失权的节点，先查归属/配置，不要调容量；</li>
 *   <li>{@code routedToStaticFallback} 大于 0 = 有单元没有归属快照，走了旧的
 *       {@code ZoneUnit.NodeId} 口径；P0 允许，P1 要逐步收敛到 0；</li>
 *   <li>{@code onlineUsers=n/a} = 该单元不在本机，在线数只能由持有它的节点回答。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态，可被任意线程调用。
 */
public final class PlacementReport {

    /**
     * 一种输出的分隔符组合：字段之间、字段名与值之间、复合值内部。
     *
     * <p>两种形状共用同一套字段名与取值逻辑，只有分隔符不同 —— 这样加字段时不会出现
     * 「人读的那份加了、机器那份忘了」的漂移。
     */
    private record Sep(char between, char nameValue, char inner) {

        /** 人读：一行一个字段，{@code name:value}，复合值内部用 {@code =}。 */
        static final Sep HUMAN = new Sep('\n', ':', '=');

        /** 机器：空格分隔的 logfmt {@code name=value}，复合值内部用 {@code :}（值里不能再出现 {@code =}）。 */
        static final Sep MACHINE = new Sep(' ', '=', ':');
    }

    private PlacementReport() {
    }

    /**
     * 拼一份完整报告（管理命令用）：头部 + 计数 + <b>全部单元</b>。
     *
     * @param snapshot           当前快照（不能为 {@code null}）
     * @param stats              计数（不能为 {@code null}）
     * @param localNodeId        本进程节点 id；{@code <= 0} = 未知
     * @param nowMs              当前时刻（用于算租约剩余）
     * @param ageMs              快照年龄；{@code -1} = 还没成功加载
     * @param lastError          最近一次刷新失败的原因；空串 = 没有失败
     * @param onlineUsersOfUnit  单元在线数；返回 {@code null}/负数时显示 {@code n/a}
     * @param sourceName         来源名
     */
    public static String describe(PlacementSnapshot snapshot, PlacementStats stats, int localNodeId,
                                  long nowMs, long ageMs, String lastError,
                                  Function<Integer, Integer> onlineUsersOfUnit, String sourceName) {
        StringBuilder sb = new StringBuilder(512);
        appendHeader(sb, Sep.HUMAN, snapshot, stats, localNodeId, ageMs, lastError, sourceName);
        for (UnitPlacement placement : snapshot.units().values()) {
            appendUnit(sb, Sep.HUMAN, placement, nowMs, onlineUsersOfUnit, localNodeId);
        }
        // 调用方会直接在后面接自己的一段（{@code AdminHandler_PlacementInfo} 追加 scope 摘要），
        // 末尾保留换行才能保证追加内容另起一行。
        return sb.append('\n').toString();
    }

    /**
     * 周期日志用：<b>单行 logfmt</b>，只列非 {@code ACTIVE} 的单元。
     *
     * <p><b>为什么必须单行</b>：多行消息在控制台、{@code tail}、{@code grep}、Filebeat / Loki
     * 这类按行采集的链路里会散成十几条没有时间戳的裸行 —— 既不能定位也不能聚合。
     * 指标日志的读者是采集器与扫一眼的值班人，所以一条记录必须是一行；人读的全量报告见
     * {@link #describe}。
     *
     * <p><b>为什么不全列</b>：正常部署里绝大多数单元是 {@code ACTIVE}，每轮把几百行
     * 正常单元打进日志只会把异常行淹掉。管理命令要全量，日志只要「不正常的那几个」。
     *
     * <p><b>{@code placement.abnormal=0} 也要打</b>：它是「这一刻确实扫过、且没有异常」的证据；
     * 不打这一行时，「没有异常」与「报告没跑」长得一样。
     *
     * <p><b>值里不能有空格</b>：这是 logfmt 能被大盘切词的前提，所以来源名与失败原因都会先经
     * {@link #token} 把空白压成 {@code _}。完整原因仍在 {@code describe()} 与刷新失败的 WARN 里。
     */
    public static String summary(PlacementSnapshot snapshot, PlacementStats stats, int localNodeId,
                                 long nowMs, long ageMs, String lastError, String sourceName) {
        StringBuilder sb = new StringBuilder(320);
        appendHeader(sb, Sep.MACHINE, snapshot, stats, localNodeId, ageMs,
                token(lastError), token(sourceName));
        StringBuilder detail = new StringBuilder();
        int abnormal = 0;
        for (UnitPlacement placement : snapshot.units().values()) {
            if (placement.state() == PlacementState.ACTIVE) {
                continue;
            }
            if (detail.length() > 0) {
                detail.append(',');
            }
            // 形如 71:DRAINING:2（单元 id : 状态 : 持有节点），值内只用 ':' 与 ','，可被大盘再切一层。
            detail.append(placement.unitId())
                    .append(Sep.MACHINE.inner()).append(placement.state().name())
                    .append(Sep.MACHINE.inner()).append(placement.ownerNodeId());
            abnormal++;
        }
        appendToken(sb, Sep.MACHINE, "placement.abnormal" + Sep.MACHINE.nameValue() + abnormal);
        if (detail.length() > 0) {
            appendToken(sb, Sep.MACHINE, "placement.detail" + Sep.MACHINE.nameValue() + detail);
        }
        return sb.toString();
    }

    /** 非 {@code ACTIVE} 的单元数：周期日志的告警判据（大于 0 才值得 WARN）。 */
    public static int abnormalUnitCount(PlacementSnapshot snapshot) {
        int abnormal = 0;
        for (UnitPlacement placement : snapshot.units().values()) {
            if (placement.state() != PlacementState.ACTIVE) {
                abnormal++;
            }
        }
        return abnormal;
    }

    private static void appendHeader(StringBuilder sb, Sep sep, PlacementSnapshot snapshot, PlacementStats stats,
                                     int localNodeId, long ageMs, String lastError, String sourceName) {
        appendToken(sb, sep, "placement.source" + sep.nameValue() + sourceName);
        appendToken(sb, sep, "placement.version" + sep.nameValue() + snapshot.version());
        appendToken(sb, sep, "placement.loadedAtMs" + sep.nameValue() + snapshot.loadedAtMs());
        appendToken(sb, sep, "placement.ageMs" + sep.nameValue() + (ageMs < 0 ? "n/a" : ageMs));
        appendToken(sb, sep, "placement.localNodeId" + sep.nameValue() + localNodeId);
        appendToken(sb, sep, "placement.unitCount" + sep.nameValue() + snapshot.unitCount());
        appendToken(sb, sep, "placement.states" + sep.nameValue() + statesText(snapshot, sep.inner()));
        appendToken(sb, sep, "placement.lastError" + sep.nameValue() + oneLine(lastError));
        for (Map.Entry<String, Long> entry : stats.snapshot().entrySet()) {
            appendToken(sb, sep, "placement." + entry.getKey() + sep.nameValue() + entry.getValue());
        }
    }

    private static String statesText(PlacementSnapshot snapshot, char kv) {
        Map<PlacementState, Integer> stateCounts = snapshot.stateCounts();
        StringBuilder sb = new StringBuilder(64);
        for (PlacementState state : PlacementState.values()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(state.name()).append(kv).append(stateCounts.getOrDefault(state, Integer.valueOf(0)));
        }
        return sb.toString();
    }

    private static void appendToken(StringBuilder sb, Sep sep, String token) {
        if (sb.length() > 0) {
            sb.append(sep.between());
        }
        sb.append(token);
    }

    private static void appendUnit(StringBuilder sb, Sep sep, UnitPlacement placement, long nowMs,
                                   Function<Integer, Integer> onlineUsersOfUnit, int localNodeId) {
        Integer online = onlineUsersOfUnit == null ? null : onlineUsersOfUnit.apply(placement.unitId());
        appendToken(sb, sep, "unit." + placement.unitId() + sep.nameValue()
                + "owner" + sep.inner() + placement.ownerNodeId()
                + " epoch" + sep.inner() + placement.ownerEpoch()
                + " state" + sep.inner() + placement.state().name()
                + " leaseRemainingMs" + sep.inner() + placement.leaseRemainingMs(nowMs)
                + " onlineUsers" + sep.inner() + (online == null || online.intValue() < 0 ? "n/a" : online.toString())
                + " local" + sep.inner() + (localNodeId > 0 && placement.ownerNodeId() == localNodeId));
    }

    /** 单行输出的前提：异常原因里的换行必须压平，否则「一条记录一行」立刻失效。 */
    private static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\r', ' ').replace('\n', ' ');
    }

    /**
     * logfmt 值化：先把换行压平，再把剩余空白压成 {@code _}。
     *
     * <p>值里一旦出现空格，整行就会被切成两段 {@code key} 与孤立的 {@code value}，
     * 大盘解析出来是「多了一个空字段」而不是报错 —— 这是最难发现的一类格式事故，
     * 所以在写入端就压掉，而不是指望下游容错。
     */
    private static String token(String text) {
        return oneLine(text).replaceAll("\\s+", "_");
    }
}