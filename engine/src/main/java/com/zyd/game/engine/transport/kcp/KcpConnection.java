package com.zyd.game.engine.transport.kcp;

import com.zyd.game.engine.transport.kcp.internal.Kcp;

/**
 * 一条 KCP 连接的<b>稳定门面</b>：可靠有序的消息收发 + 定时推进。
 *
 * <h2>定位</h2>
 * 这是引擎与压测端共用的唯一入口。真正的协议实现在
 * {@code com.zyd.game.engine.transport.kcp.internal}（vendored，非契约、模块外不可见）——
 * 所以消费方只依赖本类，上游算法升级/修正不会把 API 变化传导出去。
 *
 * <h2>消息边界（引擎依赖它）</h2>
 * <b>一次 {@link #send(byte[], int, int)} = 一条消息</b>；{@link #receive(byte[], int, int)}
 * 一次返回一条完整消息。引擎把“一条消息”当“一条引擎帧”，于是服务端的派发逻辑与裸 UDP
 * 完全一致（一条消息必须正好是一帧）。
 *
 * <h2>并发约定（改这里之前必读）</h2>
 * <b>非线程安全</b>。所有方法必须由<b>同一个</b>执行上下文调用。引擎里那个上下文是
 * DatagramChannel 的 EventLoop：入站（{@link #input} / {@link #receive}）、定时器
 * （{@link #update}）、业务发送（{@code KcpSessionImpl.writeOutByteBuf} 投递的任务）
 * 全部落在那里。压测端自己保证单线程。
 * <p>
 * 多线程调用的现象是“偶发丢消息 / 顺序错乱”，不会抛异常，极难复现 —— 所以不要为了省一次
 * 投递而在这里加锁或“看起来原子”的字段。
 *
 * <h2>时间</h2>
 * {@code nowMs} 必须是 32 位毫秒（允许回绕）。引擎用 {@link KcpClock#nowMs()}；
 * 压测端用同一个。先后比较由内部按 32 位回绕规则处理。
 */
public final class KcpConnection {

    /**
     * 输出出口：每凑够一个 UDP 数据报就回调一次。
     * <p>
     * <b>实现方必须立刻复制或写出</b> {@code data[offset, offset+length)}：缓冲区是复用的，
     * 回调返回后会被下一条数据报覆盖。
     */
    public interface Output {
        void output(byte[] data, int offset, int length, KcpConnection connection);
    }

    private final int conv;
    private final Kcp kcp;

    /**
     * 建一条连接。
     *
     * @param conv   连接标识；两端必须相同。服务端按“对端地址 + conv”区分连接，
     *               所以不同对端用同一个 conv 也不会串（键里含地址）
     * @param output 数据报出口（非 {@code null}）
     */
    public KcpConnection(int conv, Output output) {
        if (output == null) {
            throw new IllegalArgumentException("KcpConnection 的 output 不能为 null：没有出口时"
                    + "KCP 无法把 ACK/重传发出去，表现是「永远收不到对端消息」");
        }
        this.conv = conv;
        this.kcp = new Kcp(conv);
        // 这里把 this 交给内部对象（this-escape）：Kcp 构造期不会回调 output，
        // 且本对象在构造返回前不会被其它线程看到，所以是安全的。换成“构造后再 setOutput”
        // 会让“忘记设置出口”变成运行期静默丢包，不如在构造签名里强制。
        this.kcp.setOutput((data, offset, length, k) -> output.output(data, offset, length, this));
    }

    /** 连接标识（线上字段；服务端按它把数据报归到连接）。 */
    public int conv() {
        return conv;
    }

    /** 应用一组已校验参数（引擎与压测端共用同一份，保证两端语义一致）。 */
    public void configure(KcpParameters parameters) {
        kcp.setMtu(parameters.mtu());
        kcp.wndSize(parameters.sndWnd(), parameters.rcvWnd());
        kcp.nodelay(parameters.nodelay(), parameters.interval(),
                parameters.fastResend(), parameters.noCongestionControl() ? 1 : 0);
    }

    /**
     * 发一条消息（引擎里 = 一条帧）。
     *
     * @return 接收的字节数；{@code -2} = 消息太大（分段数达到接收窗口上限）
     */
    public int send(byte[] payload, int offset, int length) {
        return kcp.send(payload, offset, length);
    }

    /**
     * 取一条完整消息。
     *
     * @return 消息长度；{@code -1} = 还没有完整消息；{@code -3} = 目标数组太小
     */
    public int receive(byte[] dst, int offset, int maxLength) {
        return kcp.recv(dst, offset, maxLength);
    }

    /** 下一条完整消息的长度；{@code -1} = 还没收齐。 */
    public int peekSize() {
        return kcp.peekSize();
    }

    /**
     * 喂入一个 UDP 数据报。
     *
     * @return {@code 0} = 正常；负数 = 数据报非法（调用方丢弃它，<b>不要</b>关连接）
     */
    public int input(byte[] datagram, int offset, int length) {
        return kcp.input(datagram, offset, length);
    }

    /** 推进时钟（到了刷新间隔会自动 flush）。必须周期性调用，否则不会重传。 */
    public void update(int nowMs) {
        kcp.update(nowMs);
    }

    /** 立刻把待发数据/ACK 发出去。 */
    public void flush() {
        kcp.flush();
    }

    /** 是否已经死链（重传次数达到上限）。 */
    public boolean isDead() {
        return kcp.isDead();
    }

    /** 待发 + 已发未确认的分段数（背压判据）。 */
    public int waitSnd() {
        return kcp.waitSnd();
    }

    /**
     * 是否还有需要 flush 的内容（待发数据 / 待确认数据 / 待回 ACK / 窗口探测）。
     * <p>
     * <b>给谁用</b>：引擎的按需调度（{@code KcpTicker}）—— 什么都没待办时<b>不挂定时器</b>，
     * 这是"空闲连接不吃 CPU"的唯一依据。见 {@code Kcp.pendingOutput()} 的说明。
     */
    public boolean pendingOutput() {
        return kcp.pendingOutput();
    }

    /** 内部刷新间隔（毫秒）；定时器按它调度。 */
    public int interval() {
        return kcp.interval();
    }

    /** 当前 MTU（字节）。 */
    public int mtu() {
        return kcp.mtu();
    }

    /** 当前 RTO（毫秒）；日志里用它回答“重传为什么这么慢”。 */
    public int rto() {
        return kcp.rto();
    }

    /** 平滑 RTT（毫秒）；0 = 还没有样本。 */
    public int srtt() {
        return kcp.srtt();
    }

    /** 读数据报的 conv（前 4 字节，小端）；不足 4 字节返回 0。 */
    public static int readConv(byte[] datagram, int offset, int length) {
        return Kcp.readConv(datagram, offset, length);
    }
}
