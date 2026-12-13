package com.zyd.game.gameserver.peer;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;

/**
 * <b>入站口令校验的统一包装</b>：给一组已绑定的处理器套上「口令不对就拒绝」的外壳。
 *
 * <h2>为什么口令在业务之前校验</h2>
 * 互调层本身没有鉴权（内网信任），而有些操作能踢人、发物品、建账号。配了 {@code token} 就该让
 * 「谁能调这些操作」从「能连到端口的人」收窄成「知道口令的人」；校验放在去重与执行之前，
 * 错口令连去重表都不写。
 *
 * <h2>为什么不匹配时回 {@code REJECTED/BAD_TOKEN}</h2>
 * 不是静默成功（运维会以为操作成功了），也不是 {@code FAILED}（调用方会把它当成「对端坏了」去重试，
 * 而重试永远不会成功）。
 *
 * <h2>为什么收在一处</h2>
 * 这段包装曾经在每个入站操作里各抄一遍（踢人、账号解析、实名、用户解析、物品快照 / 发放 / 兑换，
 * 以及不经契约绑定的配置刷新广播）。八份副本任何一份写错（例如比对了没去空白的口令、或校验放在了去重之后），
 * 都只在那个操作上出问题，而且不会有人发现另外几份有没有同样的问题。口径只在这里定义一次：
 * 成表的处理器走 {@link #guard}，单个处理器走 {@link #require}。
 *
 * <p><b>空口令 = 不校验</b>：与跨服互调同级别（内网信任）。生产多服部署建议配置口令。
 *
 * <p><b>配置两侧空白不算数</b>：{@code msConfig.xml} 里把值写成 {@code token="secret "} 很常见，
 * 严格比对会让「与对端只差一个空格」永远校验失败，而且报错不会指出原因。
 *
 * <p><b>并发</b>：无状态；返回的处理器只捕获不可变值，可被不同会话的 lane 并发调用。
 */
public final class TokenGuard {

    /** 口令在调用上下文里的键（出站侧写入、入站侧读取）。 */
    public static final String CONTEXT_KEY = "token";

    /** 口令不匹配时的机器可读原因码。 */
    public static final String REASON_BAD_TOKEN = "BAD_TOKEN";

    private TokenGuard() {
    }

    /**
     * 给处理器套上口令校验。
     *
     * @param handlers      操作名 → 已绑定的处理器
     * @param expectedToken 期望口令；{@code null}、空串或纯空白 = 不校验（原样返回 {@code handlers}）
     * @return 套了校验的新表；不校验时就是入参本身
     */
    public static Map<String, PeerCallHandler> guard(Map<String, PeerCallHandler> handlers, String expectedToken) {
        String token = normalize(expectedToken);
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            String operation = entry.getKey();
            PeerCallHandler delegate = entry.getValue();
            guarded.put(operation, call -> {
                require(operation, call, token);
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    /**
     * 校验一次调用的口令；不匹配就抛 {@link PeerCallRejectedException}（{@code REJECTED/BAD_TOKEN}）。
     *
     * <p>给<b>不经契约绑定</b>的入站操作用（例如用 {@code PeerOperations.register} 直接登记的
     * {@code reload.config}）：它的处理器是一个整体，没有「操作名 → 处理器」的表可以包装，
     * 但口令口径必须与上面七类操作完全一致 —— 所以比对、去空白、原因码、提示语都只在这里定义。
     *
     * @param operation     操作名，只用于提示语与日志定位
     * @param call          一次互调请求
     * @param expectedToken 期望口令；{@code null}、空串或纯空白 = 不校验
     */
    public static void require(String operation, PeerCall call, String expectedToken) {
        String token = normalize(expectedToken);
        if (token.isEmpty()) {
            return;
        }
        if (!token.equals(call.contextOrEmpty(CONTEXT_KEY))) {
            throw new PeerCallRejectedException(REASON_BAD_TOKEN,
                    "口令不匹配：" + operation + " 只接受配置里 token 一致的对端");
        }
    }

    /** {@code null} 与纯空白都视为「没配口令」。 */
    private static String normalize(String expectedToken) {
        return expectedToken == null ? "" : expectedToken.trim();
    }
}
