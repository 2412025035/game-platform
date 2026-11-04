package com.zyd.game.engine.transport.kcp.internal;

/**
 * KCP 输出出口：{@link Kcp} 每凑够一个数据报就回调一次。
 *
 * <p>
 * <b>实现方必须立刻复制</b>（或同步写出）{@code data[offset, offset+length)}：
 * 缓冲区是 {@link Kcp} 复用的内部数组，回调返回后会被下一条数据报覆盖。
 *
 * <p>
 * <b>为什么是回调而不是返回列表</b>：{@code ikcp_flush} 在一次调用里可能输出多个数据报
 * （受 MTU 限制），逐条回调可以让上层边组边发，不必再攒一个列表。
 *
 * <p>
 * <b>线程</b>：回调在调用 {@link Kcp#update(int)} / {@link Kcp#flush()} 的那个线程上执行，
 * 不会另起线程。
 */
public interface KcpOutput {

    /**
     * 一个完整的数据报（一个或多个 KCP 分段）已经组好。
     *
     * @param data   缓冲区（复用，回调返回后失效）
     * @param offset 起始偏移
     * @param length 字节数（{@code > 0}）
     * @param kcp    产生这条数据报的连接（用来取 {@link Kcp#conv()} 等）
     */
    void output(byte[] data, int offset, int length, Kcp kcp);
}
