package com.zyd.game.gameserver.user.settlement;

import java.util.Optional;

/**
 * <b>结算入账记录口</b>：判重与「这一局这个人算过了吗」的<b>唯一依据</b>。
 *
 * <h2>为什么需要它（而不是只看累计分）</h2>
 * 累计分只能回答「现在多少」，回答不了「这一局的这一份算过没有」。重投两次与正常加两次
 * 在累计分上长得一模一样，事后无法区分。本表以 {@code (RoundId, UserId)} 为身份记一行，
 * 重投命中同一行 → 直接返回 {@code DUPLICATE}，不再加分。
 *
 * <h2>分片</h2>
 * {@code userId} 是分片键（与物品 / 邮箱同源，落同一个 {@code user_z<originZoneId>}）：
 * 同一玩家的结算、积分与物品必须能在一个库里核对。
 *
 * <h2>写入顺序</h2>
 * 先写本表（判重身份）再改积分，还是反过来？选<b>先写本表</b>：万一之后崩溃，
 * 结果是「记了账但分没加」——可以被对账发现（记录有、积分没变）；
 * 反过来是「分加了但没有记录」，下次重投会再加一次。不可自愈的那一侧不能留窗口。
 *
 * <p><b>并发</b>：实现必须线程安全；同一用户的调用由写闸门串行化。
 */
public interface SettlementRecordStore {

    /**
     * 一条已入账的结算。
     *
     * @param roundId    一局身份
     * @param userId     玩家
     * @param roomId     房号（复盘）
     * @param roomTypeId 房型（复盘）
     * @param seat       座位（复盘）
     * @param scoreDelta 本局分数变化
     * @param appliedAtMs 入账时刻（保留期按它清理）
     */
    record Record(String roundId, long userId, String roomId, String roomTypeId, int seat, long scoreDelta,
                  long appliedAtMs) {
    }

    /**
     * 按 {@code (userId, roundId)} 查。
     *
     * <p><b>必须带 {@code userId}</b>：记录按玩家分片；只给 {@code roundId} 只能扫全库。
     *
     * @return 记录；没算过为空
     */
    Optional<Record> find(long userId, String roundId);

    /**
     * 记录一条。
     *
     * @throws SettlementRecordConflictException 同一个 {@code (roundId, userId)} 已经存在
     *                                          （并发重复已发生：调用方必须回查而不是再加一次分）
     */
    void save(Record record);
}
