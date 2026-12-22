package com.zyd.game.gameserver.user.item;

import java.util.List;
import java.util.Optional;

/**
 * <b>命令记录口</b>：判重与结果查询的<b>唯一依据</b>。
 *
 * <h2>为什么需要它（而不只用审计流水判重）</h2>
 * 流水只给「需要审计」的物品记（`ItemDefine.storage = ledger`）。<b>没有流水的物品没有判重依据</b>，
 * 重试就会重复发放。本表为每个<b>已成功执行</b>的命令记一行，与形态无关 ——
 * 这样「同一条命令只产生一次资产结果」对所有物品都成立。
 *
 * <h2>与流水的关系</h2>
 * <ul>
 *   <li>本接口回答「这条命令做过没有、结论是什么」；</li>
 *   <li>审计流水回答「这条命令改了什么」（只有声明审计的物品才有）；</li>
 *   <li>余额表回答「现在有多少」。三者都不互相替代。</li>
 * </ul>
 *
 * <h2>写入顺序与保留期</h2>
 * 余额 → 本表 → 流水（顺序由组合根的 {@code OrderedFlushTarget} 保证）。本表按时间清理，
 * <b>保留窗口必须覆盖允许的重试窗口</b>（`reliable-delivery-design` §3.3）——
 * 清理之后旧命令会被当成新命令，等于重放窗口重新打开。
 *
 * <h2>只记成功</h2>
 * 只记录 {@code SUCCESS}：被拒绝的命令没有改变资产，重新求值不会造成重复发放，
 * 而记录拒绝会让「配置修好之后用同一个 id 重试」永远失败。重试时若查到记录，
 * 直接返回原结果（{@link #find}）。
 *
 * <h2>分片契约（与余额同源）</h2>
 * <ul>
 *   <li><b>{@code userId} 是分片键</b>：命令记录必须与 {@code user_item} 落在同一个目标，
 *       否则「余额扣了、判重记录写到了别的库」；</li>
 *   <li><b>禁止不带 {@code userId} 的查询</b>：那会广播扫全库，并把别人的同名命令当成自己的
 *       （旧签名已于 2026-12-02 删除，不保留兼容重载）；</li>
 *   <li><b>排障</b>：DEBUG 日志里的 {@code <shard 目标> ...} 就是这条 SQL 的去向；
 *       代码里要主动问时用 {@code ShardedStore#targetOf(long)}。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须线程安全（无状态 + 单条 SQL 即可）。
 */
public interface ItemCommandRecordStore {

    /**
     * 一条已成功执行的命令。
     *
     * @param commandId     幂等键
     * @param userId        目标用户
     * @param payloadDigest 载荷摘要（{@link ItemCommandDigests} 的产物）
     * @param result        结论名（{@code ItemResult} 的 {@code name()}）
     * @param createdAtMs   受理时刻（保留期按它清理）
     * @param operator      操作员标识（GM 认证会话产生；非 GM 为空串）—— 负余额/追缴可解释证据
     * @param reason        变更原因（{@code ItemChangeReason} 常量；旧记录为空串）
     */
    record Record(String commandId, long userId, String payloadDigest, String result, long createdAtMs,
                  String operator, String reason) {

        public Record {
            if (operator == null) {
                operator = "";
            }
            if (reason == null) {
                reason = "";
            }
        }
    }

    /**
     * 按 {@code (userId, commandId)} 查。
     *
     * <p><b>为什么必须带 {@code userId}</b>：命令记录按 {@code userId} 分片（与余额同源）。
     * 只给 {@code commandId} 时，分片实现只能扫全部库 —— 那既是性能灾难，
     * 也会把别的分片里的同名命令当成自己的判重依据。旧签名在 2026-12-02 删除，不保留兼容重载：
     * 留着它等于给「静默广播扫库」留一个入口。
     *
     * @return 记录；没做过为空
     */
    Optional<Record> find(long userId, String commandId);

    /** 记录一条（已成功执行）。 */
    void save(Record record);

    /**
     * 批量记录（日志刷库用）：一条语句写多行。
     *
     * <p>默认实现逐条 {@link #save}；真库实现应覆盖成一条多行 INSERT。
     */
    default void saveAll(List<Record> records) {
        if (records == null) {
            return;
        }
        for (Record record : records) {
            save(record);
        }
    }
}
