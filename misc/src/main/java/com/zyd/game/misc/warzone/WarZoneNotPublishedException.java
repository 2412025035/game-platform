package com.zyd.game.misc.warzone;

/**
 * 某个用途在该时刻<b>没有任何已发布版本</b>。
 *
 * <p><b>为什么抛而不是返回空结果</b>：返回一个「空战区列表」会让调用方以为
 * 「这个用途下确实没有战区」，于是把玩家路由到不存在的地方 —— 而真实原因是
 * 「还没发布」或「版本已过期」。任务书 §8.3 的验收里明确写了「无结果时明确不可用」。
 */
public class WarZoneNotPublishedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String purpose;
    private final long atMs;

    public WarZoneNotPublishedException(String purpose, long atMs) {
        super("用途 " + purpose + " 在 atMs=" + atMs + " 没有可用的已发布战区版本"
                + "（先检查是否从未发布、或版本已过期）");
        this.purpose = purpose;
        this.atMs = atMs;
    }

    public String purpose() {
        return purpose;
    }

    public long atMs() {
        return atMs;
    }
}