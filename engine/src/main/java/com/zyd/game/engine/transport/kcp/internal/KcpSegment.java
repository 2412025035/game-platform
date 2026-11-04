package com.zyd.game.engine.transport.kcp.internal;

/**
 * KCP 的一个分段（{@code ikcp.h} 里 {@code struct IKCPSEG} 的移植）。
 *
 * <p>
 * <b>定位</b>：内部实现类型，<b>不属于</b>引擎契约（本包不导出）。只有 {@link Kcp} 读写它。
 *
 * <p>
 * <b>为什么字段全是 {@code int}</b>：KCP 线上字段是 uint32 / uint16 / uint8，而 Java 的
 * {@code int} 恰好是 32 位。序列号（{@code sn} / {@code una} / {@code ts}）靠
 * “32 位整数减法自然回绕”做先后比较（见 {@link Kcp#diff(int, int)}），所以这里
 * <b>不能</b>改成 {@code long} —— 改成 long 会让回绕语义消失，49 天后序号比较出错，
 * 而现象只是“偶发卡顿”，极难定位。
 *
 * <p>
 * <b>并发约定</b>：不线程安全。它只被所属的 {@link Kcp} 在单一上下文（引擎里是
 * DatagramChannel 的 EventLoop）中访问。
 */
final class KcpSegment {

    int conv;
    int cmd;
    int frg;
    int wnd;
    int ts;
    int sn;
    int una;
    int len;
    int resendts;
    int rto;
    int fastack;
    int xmit;

    /** 负载；长度等于 {@link #len}（不做 capacity 预留，避免“数组比 len 长”这种隐形差异）。 */
    byte[] data;
}
