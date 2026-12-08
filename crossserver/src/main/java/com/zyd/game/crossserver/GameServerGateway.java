package com.zyd.game.crossserver;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * 跨服回源游戏服的<b>三条通道</b>（设计 §7.2）。
 *
 * <p><b>为什么拆成三个方法而不是一个通用调用</b>：三条通道的失败语义完全不同 ——
 * 邮件可以重试、实时动作必须区分「业务拒绝」与「不知道结果」、通知可以丢。
 * 一个通用方法会让调用方在「超时到底算不算执行」上自行发挥，而那些判断必须由框架统一给出。
 *
 * <p><b>为什么是接口</b>：本模块不依赖 mainserver，也不该持有玩家分片库的连接。
 * 具体实现（按 {@code zoneId → 游戏服 Endpoint} 寻址、走 {@code peer.proto}）由 P4 的
 * 游戏服侧与组合根提供。用例用替身即可验证「断线降级到邮件」这类语义。
 */
public interface GameServerGateway {

    /**
     * <b>通道 A：邮件</b>。异步发奖/结算的首选。
     *
     * @param zoneId    目标区服（决定落到哪个 {@code user_z*}）
     * @param commandId 确定性幂等键（见 {@link CrossCommandIds}）；重复投递不得重复发奖
     * @param payload   业务负载（邮件草稿）
     */
    void deliverMail(int zoneId, String commandId, byte[] payload);

    /**
     * <b>通道 B：实时动作</b>（跨服砍价、实时扣费）。
     *
     * <p>返回的 future 必须给出<b>四种明确结论</b>之一（由接收方定义，见设计 §7.2）：
     * {@code COMMITTED} / {@code REJECTED} / {@code USER_OFFLINE} / {@code UNKNOWN}。
     * 实现<b>不得</b>把「超时」折成 {@code COMMITTED}；调用方据此决定是否降级到通道 A。
     *
     * @param zoneId    用户所在区服
     * @param userId    目标用户
     * @param commandId 确定性幂等键（重试必须复用同一个）
     * @param operation 游戏服侧操作名（与 {@code @PeerContract} 一致）
     * @param payload   业务负载
     */
    CompletableFuture<byte[]> callUserAction(int zoneId, long userId, String commandId, String operation,
                                            byte[] payload);

    /**
     * <b>通道 C：可丢通知</b>（进度条、红点、成员变动）。离线或失败直接丢弃。
     */
    void notify(int zoneId, String event, byte[] payload);

    /** 只发通知、不做任何回源的网关（单机联调 / 用例）。 */
    static GameServerGateway noop() {
        return new GameServerGateway() {
            @Override
            public void deliverMail(int zoneId, String commandId, byte[] payload) {
                // 静默接受：联调环境没有回源目标
            }

            @Override
            public CompletableFuture<byte[]> callUserAction(int zoneId, long userId, String commandId,
                                                           String operation, byte[] payload) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException("noop 网关不支持实时动作"));
            }

            @Override
            public void notify(int zoneId, String event, byte[] payload) {
                // 可丢通知：noop 直接丢
            }
        };
    }

    /** 参数校验（实现可以复用）：幂等键不能为空，否则重试没有判据。 */
    static String requireCommandId(String commandId) {
        Objects.requireNonNull(commandId, "commandId");
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空：重试必须能判重");
        }
        return commandId;
    }
}
