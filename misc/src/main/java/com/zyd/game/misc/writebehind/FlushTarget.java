package com.zyd.game.misc.writebehind;

import java.util.List;
import java.util.Map;

/**
 * <b>一个「攒内存 + 批量落库」的目标</b>：物品余额、邮件、统计计数……任何需要 write-behind 的小模块
 * 实现它，就能拿到统一的节奏控制、失败告警、关服兜底与状态上报。
 *
 * <h2>为什么做成公共抽象</h2>
 * 每个模块各写一份「定时刷 + 失败重试 + 关服刷一次」的结果是：节奏各自硬编码、
 * 失败各有各的日志格式、关服兜底有的模块有、有的没有 —— 而运维要按同一套判据看它们。
 * 抽象成一处之后，<b>频度是参数</b>（{@code <模块名>.flushIntervalMs}），
 * 兜底与告警是共享的。
 *
 * <h2>实现者必须保证的三件事</h2>
 * <ul>
 *   <li><b>刷失败时条目留在自己手里</b>：{@link #flush()} 抛异常不代表可以丢数据，
 *       下一轮必须还能刷到它们（否则「重试」只是句空话）；</li>
 *   <li><b>{@link #pendingCount()} 是 O(1)</b>：它会被状态上报与积压告警按秒调用；</li>
 *   <li><b>{@link #snapshotPending()} 要能完整重建待落库内容</b>：它是关服兜底（落盘）的唯一来源，
 *       少一个字段就意味着补写时数据不对，而那种错误在补写成功时看起来一切正常。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@link #flush()} 可能被调度线程、业务线程（强制刷）与关服线程同时调用，
 * 实现必须自己串行化（本仓库用 {@code ReentrantLock}）；{@link #pendingCount()} 与
 * {@link #snapshotPending()} 必须线程安全。
 */
public interface FlushTarget {

    /**
     * 模块名：既是参数表的表名（{@code config_param.TableName}），也是状态与日志里的标识。
     *
     * <p><b>不要带点</b>：{@code config_param} 的键是 {@code (TableName, ParamKey)} 两列，
     * 表名里再带点会让「显示用的 {@code 表.键}」变得有歧义。
     *
     * @return 模块名，例如 {@code item}
     */
    String name();

    /** 参数缺失时的间隔（毫秒）；应当等于「引入参数之前的行为」。 */
    long defaultIntervalMs();

    /** 允许的最小间隔（毫秒）。 */
    long minIntervalMs();

    /** 允许的最大间隔（毫秒）：它同时是「崩溃最多丢多久」，所以必须有上限。 */
    long maxIntervalMs();

    /** 待落库的条目数（O(1)）。 */
    int pendingCount();

    /**
     * 刷一次库。
     *
     * @return 本次写掉多少（给人看的一句话可以放进 {@link FlushOutcome#detail()}）
     * @throws RuntimeException 没刷成功；<b>条目必须留在自己手里</b>，下一轮重试
     */
    FlushOutcome flush();

    /**
     * 待落库内容的可重放快照（关服兜底用）。
     *
     * <p>值的类型只允许 JDK 基本类型与它们的集合（{@code String} / {@code Number} /
     * {@code Boolean} / {@code List} / {@code Map}）—— 公共层不依赖业务类型，
     * 这样落盘与补写都能放在公共层。
     *
     * @return 空列表 = 没有待落库内容
     */
    List<Map<String, Object>> snapshotPending();

    /**
     * 把 {@link #snapshotPending()} 的内容放回待落库（启动补写用）。
     *
     * <p><b>必须幂等</b>：同一份快照被放两次不能变成两倍。补写发生在「上次关服没刷成功」之后，
     * 而那种情况下没人能保证文件只被读一次（人工也会读）。
     *
     * @param entries 快照条目
     * @return 实际放回的条数
     */
    int restorePending(List<Map<String, Object>> entries);

    /**
     * 一次刷库的结果。
     *
     * @param written 本次写掉的条目数
     * @param detail  给人看的细节（例如 {@code balance=3 cmd=2 audit=1}），可为空串
     */
    record FlushOutcome(int written, String detail) {

        public FlushOutcome {
            if (written < 0) {
                throw new IllegalArgumentException("written 不能为负：" + written);
            }
            detail = detail == null ? "" : detail;
        }

        /** 什么都没写。 */
        public static FlushOutcome none() {
            return new FlushOutcome(0, "");
        }
    }
}
