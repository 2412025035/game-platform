package com.zyd.game.rpc.userpay;

/**
 * 支付发货请求：{@code user.pay.deliver}。
 *
 * <h2>为什么命令身份从订单号推导，而不是让调用方随便给</h2>
 * 订单号是渠道与账本共同认可的天然业务身份。若允许调用方自选 {@code commandId}，
 * 「换一个 id 重发」就会绕过接收方的判重，同一笔支付可以发多次货
 * （见 {@code archive/plans/done/reliable-delivery-design-2026-11-24.md} §2）。
 * 这里在构造期就要求 {@code commandId} 绑定 {@code orderId}：
 * 要么等于 {@code pay:<orderId>}，要么是以 {@code pay:<orderId>:} 开头的分步身份
 * （多步骤发货时步骤号在建单时冻结）。
 *
 * <h2>为什么载荷字段全部显式带上</h2>
 * 接收方要用它们独立校验与审计：金额、商品、渠道、支付时刻都不能只存在于发送方的库里 ——
 * 否则发送方的账本一旦被改，接收方无从发现。{@code payloadDigest} 让「同一个
 * {@code commandId} 换了内容」在接收方可以明确拒绝，而不是按新内容执行。
 *
 * @param commandId     命令身份；必须绑定 {@code orderId}（见 {@link #commandIdOf(String)}）
 * @param orderId       我方订单号
 * @param userId        收货用户
 * @param zoneId        收货用户所在区服
 * @param productId     商品定义 id（建单时冻结）
 * @param amountCent    支付金额（分）；整型，不出现浮点
 * @param channel       支付渠道标识
 * @param paidTimeMs    渠道给出的支付时刻；{@code 0} = 渠道未给，落账时用收到时刻
 * @param deliverVia    发货通道（{@code INVENTORY} / {@code MAIL}）；建单时冻结，重试不得改变
 * @param itemsText     规范化附件文本（{@code type:defineId:amount;...}，与邮件附件同格式）
 * @param payloadDigest 发货载荷摘要（sha256 hex）：同键不同内容据此拒绝
 */
public record PayDeliverRequest(String commandId, String orderId, long userId, int zoneId, String productId,
                                long amountCent, String channel, long paidTimeMs, String deliverVia,
                                String itemsText, String payloadDigest) {

    /** 命令身份前缀；与 {@code pay_order.DeliverCommandId} 同一口径。 */
    public static final String COMMAND_ID_PREFIX = "pay:";

    /** 分步发货时步骤号前面的分隔符：{@code pay:<orderId>:<step>}。 */
    public static final char STEP_SEPARATOR = ':';

    /** 发货通道：直接进背包（在线写库存）。 */
    public static final String VIA_INVENTORY = "INVENTORY";

    /** 发货通道：投递到邮箱（离线或不希望直接入包时）。 */
    public static final String VIA_MAIL = "MAIL";


    public PayDeliverRequest {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId 不能为空：它是这笔支付的业务身份");
        }
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空：重试必须复用同一个");
        }
        String bound = commandIdOf(orderId);
        if (!commandId.equals(bound) && !commandId.startsWith(bound + STEP_SEPARATOR)) {
            throw new IllegalArgumentException("commandId 必须绑定订单：期望「" + bound
                    + "」或「" + bound + ":<步骤>」，实际：" + commandId);
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (zoneId <= 0) {
            throw new IllegalArgumentException("zoneId 必须为正：" + zoneId);
        }
        if (productId == null || productId.isBlank()) {
            throw new IllegalArgumentException("productId 不能为空");
        }
        if (amountCent <= 0) {
            throw new IllegalArgumentException("amountCent 必须为正（单位：分）：" + amountCent);
        }
        if (channel == null || channel.isBlank()) {
            throw new IllegalArgumentException("channel 不能为空");
        }
        if (paidTimeMs < 0) {
            throw new IllegalArgumentException("paidTimeMs 不能为负：" + paidTimeMs);
        }
        if (!VIA_INVENTORY.equals(deliverVia) && !VIA_MAIL.equals(deliverVia)) {
            throw new IllegalArgumentException("deliverVia 只能是 " + VIA_INVENTORY + " 或 " + VIA_MAIL
                    + "（建单时冻结，重试不得改变），实际：" + deliverVia);
        }
        if (itemsText == null || itemsText.isBlank()) {
            throw new IllegalArgumentException("itemsText 不能为空：没有发货内容的支付不该走到这里");
        }
        if (payloadDigest == null || payloadDigest.length() != 64) {
            throw new IllegalArgumentException("payloadDigest 必须是 64 位 sha256 hex："
                    + (payloadDigest == null ? "null" : payloadDigest));
        }
    }

    /** 一笔订单的主命令身份：{@code pay:<orderId>}。 */
    public static String commandIdOf(String orderId) {
        return COMMAND_ID_PREFIX + orderId;
    }
}
