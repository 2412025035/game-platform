package com.zyd.game.misc.room.core;

/**
 * 插件开局的结果。
 *
 * @param ok     是否成功
 * @param reason 失败原因（成功时为 {@code null}）；房间据此回到 {@code WAITING}
 */
public record StartResult(boolean ok, String reason) {

    private static final StartResult SUCCESS = new StartResult(true, null);

    /** 成功。 */
    public static StartResult success() {
        return SUCCESS;
    }

    /** 失败；房间回 {@code WAITING}，不进入 {@code PLAYING}。 */
    public static StartResult fail(String reason) {
        return new StartResult(false, reason == null ? "startFailed" : reason);
    }
}
