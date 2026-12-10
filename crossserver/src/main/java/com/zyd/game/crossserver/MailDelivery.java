package com.zyd.game.crossserver;

import java.util.Objects;

/**
 * 一次邮件回源的结论（通道 A）。
 *
 * <p><b>为什么要分四种而不是一个 boolean</b>：三条通道里只有通道 A 允许「失败就下次再发」，
 * 而「下次再发」的前提是分得清这几种情况，否则会把「已经投过了」当成「没投成功」再投一次：
 * <ul>
 *   <li>{@link Outcome#DELIVERED}：本次真的写进去了；{@code mailId} 可用于对账；</li>
 *   <li>{@link Outcome#DUPLICATE}：幂等命中（之前投过）—— <b>正常结果</b>，不是失败，
 *       重试时看到它是可以的；</li>
 *   <li>{@link Outcome#REJECTED}：对端按业务规则拒绝（看不到 {@code user_z*} / 邮箱关掉 / 请求非法）；
 *       重试同样的请求只会得到同样的拒绝，要先修问题；</li>
 *   <li>{@link Outcome#UNREACHABLE}：没拿到对端结论（地址没配 / 连不上 / 超时）。
 *       这一条 <b>不能当成已投递</b>，调用方要按自己的重试策略处理。</li>
 * </ul>
 *
 * @param outcome 结论
 * @param mailId  新邮件 id；非 {@link Outcome#DELIVERED} 时为 0
 * @param detail  人可读说明（拒绝原因码 / 传输故障类型），用于日志与告警
 */
public record MailDelivery(Outcome outcome, long mailId, String detail) {

    /** 四种互斥结论。 */
    public enum Outcome {
        DELIVERED,
        DUPLICATE,
        REJECTED,
        UNREACHABLE
    }

    public MailDelivery {
        Objects.requireNonNull(outcome, "outcome");
        detail = detail == null ? "" : detail;
        if (outcome != Outcome.DELIVERED && mailId != 0) {
            throw new IllegalArgumentException("只有 DELIVERED 才带 mailId（outcome=" + outcome + "）");
        }
    }

    public static MailDelivery delivered(long mailId) {
        return new MailDelivery(Outcome.DELIVERED, mailId, "OK");
    }

    public static MailDelivery duplicate() {
        return new MailDelivery(Outcome.DUPLICATE, 0L, "DUPLICATE");
    }

    public static MailDelivery rejected(String detail) {
        return new MailDelivery(Outcome.REJECTED, 0L, detail);
    }

    public static MailDelivery unreachable(String detail) {
        return new MailDelivery(Outcome.UNREACHABLE, 0L, detail);
    }

    /** 是否算「已经完成」：{@code DELIVERED} 与 {@code DUPLICATE} 都不用再发。 */
    public boolean settled() {
        return outcome == Outcome.DELIVERED || outcome == Outcome.DUPLICATE;
    }
}
