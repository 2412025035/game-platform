package com.zyd.game.misc.room.core;

import java.util.List;
import java.util.Map;

/**
 * <b>一局结算的事实</b>：房间侧产出、回源到各玩家所属游戏服落账（见跨服匹配规划 P3）。
 *
 * <h2>为什么是「事实」而不是「动作」</h2>
 * 房间只陈述发生了什么（谁输谁赢、各座位多少分），<b>不</b>决定游戏服怎么记账
 * （加经验、改积分、写战绩、发邮件……）。同一份事实可以投给多个区服，
 * 每处按自己的业务落账；反过来，房间不需要认识任何玩家的账户结构。
 *
 * <h2>幂等键</h2>
 * {@link #roundId()} 是<b>全局唯一且确定</b>的一局身份（{@code roomId + "#" + round}）：
 * 重投、降级到邮件、切主后重复投递，都用同一个键。接收方按 {@code (roundId, userId)}
 * 判重，所以「同一 roundId 重投 N 次只落账一次」是接收方的责任，不是投递方的。
 *
 * <h2>为什么按座位带分数</h2>
 * {@link Participant#scoreDelta()} 已经按玩家展开（座位号在这里就消掉了）。
 * 游戏服只认识 {@code userId}，让它再去查座位表就等于要求它持有房间状态。
 *
 * @param roundId     一局的身份（{@code roomId#round}），幂等键的一半
 * @param roomId      房号（日志 / 对账用）
 * @param roomTypeId  房间类型（决定接收方用哪套落账规则）
 * @param round       房间内的局号（人读）
 * @param winnerSeat  胜者座位；{@code -1} 表示平局或无单一胜者
 * @param summary     人读摘要（日志 / 战绩）
 * @param detail      可选的战绩详情字节（插件自己的 proto 编码）
 * @param participants 在座玩家的结算明细；离线的玩家也在里面（结算按座位，不按在线状态）
 */
public record SettlementFact(String roundId, String roomId, String roomTypeId, int round, int winnerSeat,
                             String summary, byte[] detail, List<Participant> participants) {

    public SettlementFact {
        if (roundId == null || roundId.isBlank()) {
            throw new IllegalArgumentException("roundId 不能为空：它是幂等键的一半");
        }
        if (roomId == null || roomId.isBlank()) {
            throw new IllegalArgumentException("roomId 不能为空");
        }
        if (roomTypeId == null || roomTypeId.isBlank()) {
            throw new IllegalArgumentException("roomTypeId 不能为空");
        }
        summary = summary == null ? "" : summary;
        detail = detail == null ? new byte[0] : detail.clone();
        participants = participants == null ? List.of() : List.copyOf(participants);
    }

    @Override
    public byte[] detail() {
        return detail.clone();
    }

    /** 一局身份：{@code roomId#round}。同一个房间的同一局必然得到同一个键。 */
    public static String roundIdOf(String roomId, int round) {
        return roomId + "#" + round;
    }

    /**
     * 单个玩家的结算明细。
     *
     * @param userId     玩家
     * @param seat       座位号（对账用；落账不依赖它）
     * @param scoreDelta 本局分数变化（可为负）
     */
    public record Participant(long userId, int seat, long scoreDelta) {
        public Participant {
            if (userId <= 0) {
                throw new IllegalArgumentException("userId 必须为正：" + userId);
            }
        }
    }

    /**
     * 由房间结算结果展开成事实。
     *
     * @param roomId     房号
     * @param roomTypeId 房间类型
     * @param round      局号
     * @param seats      座位号 → 玩家 id（未在座的不放）
     * @param outcome    插件产出的结算结果
     * @return 事实
     */
    public static SettlementFact of(String roomId, String roomTypeId, int round,
                                    Map<Integer, Long> seats, SettlementOutcome outcome) {
        List<Participant> participants = new java.util.ArrayList<>(seats.size());
        seats.forEach((seat, userId) -> participants.add(new Participant(userId, seat,
                outcome.scoreDeltas().getOrDefault(seat, 0L))));
        participants.sort(java.util.Comparator.comparingInt(Participant::seat));
        return new SettlementFact(roundIdOf(roomId, round), roomId, roomTypeId, round, outcome.winnerSeat(),
                outcome.summary(), outcome.detail(), participants);
    }
}
