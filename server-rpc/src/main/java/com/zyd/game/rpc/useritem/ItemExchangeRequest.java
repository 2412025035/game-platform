package com.zyd.game.rpc.useritem;

import java.util.List;

/**
 * 同用户兑换请求：{@code user.item.exchange}。
 *
 * <p><b>{@code exchangeId} 必须由调用方生成并随每次重试携带</b>。服务端会把它拼成
 * {@code <exchangeId>:d} 与 {@code <exchangeId>:g} 两条物品命令；若服务端补一个新 id，
 * 重试就无法命中原先的扣减记录，可能重复扣减。允许的字符与长度由兑换服务最终校验，
 * 这里的 {@value #MAX_EXCHANGE_ID_BYTES} 是线格式的安全上限（62 + 2 = CommandId 的 64）。
 *
 * <p>不接受 {@code reason} / {@code operator}：兑换两侧的原因固定为 {@code EXCHANGE}，
 * 避免调用方把它混入消费、活动奖励或 GM 发放的统计口径。当前接口是内部游戏玩法入口，
 * 不绕过 GM 的受理、审批与越权校验。
 *
 * @param exchangeId 业务单号，1~62 个 {@code [A-Za-z0-9._:-]}，由调用方生成
 * @param userId     目标用户（扣与发必须是同一人）
 * @param deduct     要扣减的物品（至少一项）
 * @param grant      要发放的物品（至少一项）
 */
public record ItemExchangeRequest(String exchangeId, long userId, List<Row> deduct, List<Row> grant) {

    /** 每一侧的最大物品种数；与 {@link ItemGrantRequest#MAX_ITEMS} 同口径。 */
    public static final int MAX_ITEMS = ItemGrantRequest.MAX_ITEMS;

    /** 64 字符命令 id 减去 {@code :d} / {@code :g} 两个后缀字符。 */
    public static final int MAX_EXCHANGE_ID_BYTES = 62;

    /**
     * 兑换一侧的一项物品；{@code amount} 必须为正，方向由所在清单（deduct / grant）决定。
     *
     * @param type     {@link com.zyd.game.misc.item.ItemType#storageName()}
     * @param defineId 定义 id
     * @param amount   数量（正数）
     */
    public record Row(String type, int defineId, long amount) {
    }
}
