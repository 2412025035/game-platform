package com.zyd.game.gm.user;

/**
 * <b>操作员的发放范围不允许这次请求</b>：GM 端在受理<b>之前</b>拦下，一个字节都不会落库。
 *
 * <p><b>为什么要有它（而不是复用 400）</b>：400 表示「请求本身写错了」，
 * 403 表示「请求没错，但你这个操作员没有这个权限」。客户端与运维看到的状态码不同，
 * 处理方式也不同 —— 前者改请求，后者改授权。混成一个码，运维只能靠读消息分辨。
 *
 * <p><b>消息里要带「允许范围」</b>：只写「不允许」会让操作员去猜，然后逐个试。
 * 与运营参数白名单（{@code HotfixNotAllowedException}）同一口径。
 *
 * <p><b>并发</b>：不可变。
 */
public class GmItemScopeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient String reasonCode;

    /**
     * @param reasonCode 机器可读的原因码（{@code ITEM_SCOPE_DENIED}）
     * @param message    人读说明（含操作员、被拒的项与允许范围）
     */
    public GmItemScopeException(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    /** 机器可读原因码（返回体里用它区分「越权」与「参数错」）。 */
    public String reasonCode() {
        return reasonCode;
    }
}
