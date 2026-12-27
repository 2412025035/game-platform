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
 * 生产实现是 {@link PeerGameServerGateway}（按 {@code zoneId} 找游戏服地址、走
 * {@code peer.proto}）；用例用替身即可验证「断线降级到邮件」这类语义。
 *
 * <p><b>业务从哪拿到它</b>：{@link WarZoneUnitContext#gateway()}。判定逻辑（发什么、何时降级）
 * 属于玩法；本接口只负责「送达 / 拿到对方的结论 / 丢掉」。
 */
public interface GameServerGateway {

    /**
     * <b>通道 A：邮件</b>。异步发奖/结算的首选。
     *
     * <p><b>幂等键就在请求里</b>（{@code MailDeliverRequest.sourceCommandId}，用
     * {@link CrossCommandIds#of} 生成）：重试必须复用同一个，换一个等于允许重复发奖。
     *
     * <p><b>不会抛异常</b>：地址没配 / 连不上 / 超时都折成 {@link MailDelivery.Outcome#UNREACHABLE}。
     * 调用方必须处理它 —— 把 UNREACHABLE 当已投递就是丢件。
     *
     * @param zoneId  目标区服（决定落到哪个 {@code user_z*}）
     * @param request 邮件草稿（含幂等键）
     * @return 四种结论之一，见 {@link MailDelivery}
     */
    MailDelivery deliverMail(int zoneId, com.zyd.game.rpc.usermail.MailDeliverRequest request);

    /**
     * <b>通道 B：实时动作</b>（跨服砍价、实时扣费）。
     *
     * <p>返回的 future 给出<b>对端的结论</b>：正常完成 = 对端 {@code OK}，异常完成 = 对端拒绝或
     * 没拿到结论。至于「已提交 / 被拒 / 用户不在线」这四种业务结论，<b>由具体 operation 的应答载荷表达</b>
     * （网关不替业务解释字节）。实现<b>不得</b>把「超时」折成成功；调用方据此决定是否降级到通道 A。
     *
     * @param zoneId    用户所在区服
     * @param userId    目标用户（回填到调用上下文，对端可据此定位）
     * @param commandId 确定性幂等键（重试必须复用同一个）
     * @param operation 游戏服侧操作名（与 {@code @PeerContract} 一致，例如 {@code user.item.grant}）
     * @param payload   业务负载
     */
    CompletableFuture<byte[]> callUserAction(int zoneId, long userId, String commandId, String operation,
                                            byte[] payload);

    /**
     * <b>通道 C：可丢通知</b>（进度条、红点、成员变动）。离线或失败直接丢弃。
     *
     * <p>不抛异常、不返回结论：这条通道的价值在于「便宜」，要求确认就等于要求重试。
     *
     * @param zoneId  目标区服
     * @param event   对端操作名（同样走 {@code peer.proto} 的 operation 注册表）
     * @param payload 业务负载
     */
    void notify(int zoneId, String event, byte[] payload);

    /**
     * <b>通道 C（带目标用户）</b>：对端推送处理器从调用上下文取 {@code crossserver.userId} 找到会话。
     *
     * <p><b>为什么必须带 userId</b>：房间 {@code 2_100}/{@code 2_101} 与匹配结果都是「推给某个玩家」，
     * 不带 userId 的实现对端拿不到收件人，只能丢弃。默认实现退化到不带用户的通道（保留给旧替身）。
     *
     * @param zoneId  玩家所在区服
     * @param userId  目标玩家；{@code <= 0} 表示无特定收件人
     * @param event   对端操作名
     * @param payload 业务负载
     */
    default void notify(int zoneId, long userId, String event, byte[] payload) {
        notify(zoneId, event, payload);
    }

    /** 只发通知、不做任何回源的网关（单机联调 / 用例）。 */
    static GameServerGateway noop() {
        return new GameServerGateway() {
            @Override
            public MailDelivery deliverMail(int zoneId, com.zyd.game.rpc.usermail.MailDeliverRequest request) {
                // 不连对端就等于不可达：绝不能报 DELIVERED，否则调用方会以为奖品已经发下去了。
                return MailDelivery.unreachable("noop 网关没有回源目标");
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

    /** 参数校验（实现可以复用）：区服 id 必须为正，否则查不到任何地址。 */
    static int requireZoneId(int zoneId) {
        if (zoneId <= 0) {
            throw new IllegalArgumentException("zoneId 必须为正：" + zoneId + "（0 / 负数说明上游把区服弄丢了）");
        }
        return zoneId;
    }
}
