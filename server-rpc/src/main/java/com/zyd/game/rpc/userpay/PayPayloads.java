package com.zyd.game.rpc.userpay;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 发货载荷的规范化与摘要（<b>两侧共用同一份</b>）。
 *
 * <h2>为什么必须在契约模块里</h2>
 * 摘要的用途是「同一个 commandId 换了内容就拒绝」。发送方按自己的写法算、接收方按另一种
 * 写法算，结果永远是「摘要不一致」—— 要么全部拒绝（支付发不出货），要么有人为了让它通过
 * 而放松校验（判重失效）。所以规范化只有一个实现，两边 import 同一个类。
 *
 * <h2>规范化规则</h2>
 * 固定字段顺序，{@code key=value} 以 {@code \n} 连接；不是「把请求对象 toString」——
 * record 的 toString 随字段增删变化，而它一旦变化，历史订单的摘要就再也对不上。
 *
 * <p><b>只增不改</b>：要加字段就换一个新的摘要版本（例如 {@code v2}），旧订单继续按旧规则核对。
 */
public final class PayPayloads {

    /** 规范化版本前缀；规则改动必须换版本，否则历史摘要全部失配。 */
    private static final String VERSION = "pay-v1";

    private PayPayloads() {
    }

    /** 规范化文本（摘要的输入）。 */
    public static String canonical(String orderId, long userId, int zoneId, String productId, long amountCent,
                                   String channel, String deliverVia, String itemsText) {
        return String.join("\n",
                VERSION,
                "orderId=" + orderId,
                "userId=" + userId,
                "zoneId=" + zoneId,
                "productId=" + productId,
                "amountCent=" + amountCent,
                "channel=" + channel,
                "deliverVia=" + deliverVia,
                "items=" + itemsText);
    }

    /** 请求自身的规范化文本。 */
    public static String canonical(PayDeliverRequest request) {
        return canonical(request.orderId(), request.userId(), request.zoneId(), request.productId(),
                request.amountCent(), request.channel(), request.deliverVia(), request.itemsText());
    }

    /** 请求的载荷摘要（sha256 hex），与 {@link PayDeliverRequest#payloadDigest()} 同口径。 */
    public static String digest(PayDeliverRequest request) {
        return sha256Hex(canonical(request));
    }

    /** 摘要（sha256 hex）。 */
    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 必须提供 SHA-256", e);
        }
    }
}
