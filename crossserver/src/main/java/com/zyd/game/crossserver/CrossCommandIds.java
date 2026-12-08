package com.zyd.game.crossserver;

/**
 * 跨服命令的<b>确定性幂等键</b>拼装。
 *
 * <p><b>为什么必须确定性</b>：跨服与游戏服之间没有共享事务。重试、断线重连、降级到邮件，
 * 都可能让同一次业务动作到达两次；判重只能靠一个「同样的输入必然得到同样的键」的字符串。
 * 用随机 UUID 或不含业务身份的时间戳，判重就失效 —— 而失效的表现是重复发奖。
 *
 * <p><b>为什么键里要带 purpose 与期次</b>：同一个 {@code bizSeq}（例如某个订单号）
 * 在不同活动/不同期次里是不同的事。不带它们，跨期同名序号会被误判成重复。
 */
public final class CrossCommandIds {

    private CrossCommandIds() {
    }

    /**
     * 生成幂等键：{@code cross:<purpose>:<periodKey>:<bizSeq>[:<userId>]}。
     *
     * @param purpose   用途
     * @param periodKey 期次（例如 {@code 2026-W50}）；没有期次概念时用 {@code "-"}，不要用当前时间
     * @param bizSeq    业务序号（订单号 / 邮件 id / 结算序号）
     * @param userId    用户 id；{@code 0} = 该命令与具体用户无关（群发/公会）
     */
    public static String of(String purpose, String periodKey, String bizSeq, long userId) {
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (periodKey == null || periodKey.isBlank()) {
            throw new IllegalArgumentException("periodKey 不能为空（没有期次请显式传「-」，不要用当前时间）");
        }
        if (bizSeq == null || bizSeq.isBlank()) {
            throw new IllegalArgumentException("bizSeq 不能为空");
        }
        String base = "cross:" + purpose + ":" + periodKey + ":" + bizSeq;
        return userId > 0 ? base + ":" + userId : base;
    }
}
