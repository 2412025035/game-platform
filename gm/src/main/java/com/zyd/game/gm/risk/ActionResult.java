package com.zyd.game.gm.risk;

/**
 * <b>执行端的返回</b>：动作是否真的生效。
 *
 * <p>三种结果都进流水（{@code result=} 前缀）：成功要能追到「谁执行的」，
 * 不支持与失败更要能追到原因，否则运营只会看到「决定写了、玩家没变化」。
 *
 * @param status  结果
 * @param detail  说明（失败原因 / 不支持的原因；成功时可为空）
 */
public record ActionResult(Status status, String detail) {

    /** 结果类型。 */
    public enum Status {

        /** 已生效。 */
        SUCCEEDED("succeeded"),

        /** 执行端不支持这个动作（没有接入的游戏服就是这种）。 */
        NOT_SUPPORTED("notSupported"),

        /** 执行失败（已写明原因，可重试）。 */
        FAILED("failed");

        private final String code;

        Status(String code) {
            this.code = code;
        }

        /** 流水里 {@code result=} 的取值前缀。 */
        public String code() {
            return code;
        }
    }

    public ActionResult {
        if (status == null) {
            throw new IllegalArgumentException("status 不能为空");
        }
        detail = detail == null ? "" : detail;
    }

    public static ActionResult succeeded() {
        return new ActionResult(Status.SUCCEEDED, "");
    }

    public static ActionResult succeeded(String detail) {
        return new ActionResult(Status.SUCCEEDED, detail);
    }

    public static ActionResult notSupported(String detail) {
        return new ActionResult(Status.NOT_SUPPORTED, detail);
    }

    public static ActionResult failed(String detail) {
        return new ActionResult(Status.FAILED, detail == null || detail.isBlank() ? "unknown" : detail);
    }

    /** 写进流水的原因串：{@code succeeded} / {@code notSupported:...} / {@code failed:...}。 */
    public String resultCode() {
        return detail.isEmpty() ? status.code() : status.code() + ":" + detail;
    }
}
