package com.zyd.game.rpc.peer;

import java.util.Map;

/**
 * 处理器的返回：<b>负载 + 回填给调用方的元信息</b>。
 *
 * <p><b>为什么要有「回填 context」</b>：有些结论不是业务负载，而是调用方要用的元信息 ——
 * 例如「本次用的是哪个版本」「路由到了哪个组」。把这些塞进负载会让每个操作都自定义一套格式，
 * 而调用方（尤其是诊断工具）只想拿一个键值对。所以协议的回包里也有一张 context 表。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param payload 返回负载；{@code null} 视为空数组
 * @param context 回填的元信息；{@code null} 视为空表
 */
public record PeerResult(byte[] payload, Map<String, String> context) {

    public PeerResult {
        payload = payload == null ? new byte[0] : payload;
        context = context == null ? Map.of() : Map.copyOf(context);
    }

    public static PeerResult of(byte[] payload) {
        return new PeerResult(payload, Map.of());
    }

    public static PeerResult of(byte[] payload, Map<String, String> context) {
        return new PeerResult(payload, context);
    }
}
