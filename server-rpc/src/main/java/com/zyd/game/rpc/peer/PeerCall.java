package com.zyd.game.rpc.peer;

import java.util.Map;
import java.util.Objects;

/**
 * 一次互调请求的上下文：<b>操作名 + 上下文 + 负载</b>。
 *
 * <p><b>为什么 context 是字符串键值对</b>：协议层不该知道「战区」「版本」「服号」这些业务概念 ——
 * 同一份协议要同时服务 mainserver ↔ 跨服、跨服 ↔ mainserver、GM ↔ mainserver，
 * 每对进程需要的上下文不同。把上下文做成一张表之后，加一种新的路由规则不需要改协议。
 *
 * <p><b>负载不会是 null</b>：没有负载时是空数组（见构造器）。处理器返回 null 会被服务端当成写错。
 *
 * <p><b>并发</b>：不可变（context 与 payload 都在构造时复制/固定）。
 */
public record PeerCall(String operation, Map<String, String> context, byte[] payload) {

    public PeerCall {
        Objects.requireNonNull(operation, "operation");
        context = context == null ? Map.of() : Map.copyOf(context);
        payload = payload == null ? new byte[0] : payload;
    }

    /** 取一个上下文字段；不存在返回 {@code null}。 */
    public String context(String key) {
        return context.get(key);
    }

    /** 取一个上下文字段；不存在返回空串（只用于「缺失等价于空」的字段，别用它掩盖必需字段）。 */
    public String contextOrEmpty(String key) {
        String value = context.get(key);
        return value == null ? "" : value;
    }
}
