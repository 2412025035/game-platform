package com.zyd.game.engine.transport.kcp;

/**
 * KCP 用的 32 位毫秒时钟。
 *
 * <p>
 * <b>为什么不用 {@code System.currentTimeMillis()}</b>：系统墙钟会被 NTP 校正/手工改动
 * 往回跳，而 KCP 把时间戳当“单调递增的 32 位计数”用 —— 墙钟往回跳会让
 * {@code current - ts} 变成负数，RTT 采样被跳过，重传判定错乱。{@code nanoTime} 是单调的，
 * 截成 32 位后 49.7 天回绕一次，而 KCP 的 {@code _itimediff} 正是按回绕语义设计的。
 *
 * <p>
 * <b>为什么截成 int 而不是 long</b>：KCP 的 ts 是 uint32。用 long 会让回绕语义消失
 * （见 {@code Kcp.diff} 的注释）。服务端与客户端必须用同一种截断方式（都调本方法）。
 *
 * <p>
 * <b>并发约定</b>：纯函数，可被任意线程调用。
 */
public final class KcpClock {

    private KcpClock() {
    }

    /** 当前时间：{@code nanoTime} 的毫秒值截成 32 位（允许回绕）。 */
    public static int nowMs() {
        return (int) (System.nanoTime() / 1_000_000L);
    }
}
