package com.zyd.game.engine.api.metrics;

/**
 * 引擎的可观测出口（P2-1，2026-12-07）。
 *
 * <h2>定位</h2>
 * 这是<b>契约层</b>的唯一指标出口：{@code engine} 内部在几个固定位置回调它，
 * 部署方实现它把数据接到自己的监控系统（Micrometer / Prometheus / 自研上报）。
 * <b>引擎不依赖任何监控库</b> —— 依赖方向只允许"监控库依赖本接口"。
 *
 * <h2>为什么全是 default 方法</h2>
 * ① 未注册时用 {@link #NOOP}，一行代码都不用写；② 以后加指标<b>不破坏</b>已有实现
 * （加一个 default 方法即可，老实现继续编译）。
 *
 * <h2>性能约定（实现方必须遵守）</h2>
 * 这些方法在<b>热路径</b>上被调用（每条入站帧、每次发响应、每次会话开关）：
 * <ul>
 *   <li><b>不要阻塞</b>：不要做 IO、不要等锁、不要起线程；需要异步上报就写进无锁队列；</li>
 *   <li><b>不要抛异常</b>：引擎不会为你兜底，抛出去会被当成读异常处理，
 *       后果是关掉一条合法连接；</li>
 *   <li><b>不要做字符串拼接</b>：用数值标签（{@code msgType}）在采集端再映射成名字。</li>
 * </ul>
 *
 * <h2>线程</h2>
 * 入站/出站回调发生在 Netty EventLoop 线程；会话开关回调可能发生在会话调度线程或关服线程。
 * 实现必须线程安全。
 */
public interface EngineMetrics {

    /** 未注册时的空实现（所有回调都是空方法）。 */
    EngineMetrics NOOP = new EngineMetrics() {
    };

    /**
     * 收到一条<b>完整帧</b>（已分帧、即将交给处理器）。
     *
     * @param msgType    消息类型（帧头那 1 字节）
     * @param frameBytes 整帧字节数（= 长度前缀 + 类型 + 消息体）
     */
    default void onInboundFrame(byte msgType, int frameBytes) {
    }

    /**
     * 发出一个响应（<b>每次 sendResponse 调用一次</b>，不是每个收件人一次）。
     *
     * @param msgType    消息类型
     * @param recipients 本次响应的收件人数（已去掉 null）
     */
    default void onOutboundFrame(byte msgType, int recipients) {
    }

    /**
     * 一帧响应<b>真的交给了会话</b>（出站字节数，2026-12-10 加）。
     * <p>
     * <b>为什么需要它</b>：{@link #onOutboundFrame} 只有收件人数，没有字节数，于是
     * "出口利用率是多少"只能去网卡/云监控读，"压缩到底省了多少带宽"只能从
     * {@link #onCompressedFrame} 反推<b>入站</b>侧 —— 而压缩的收益恰恰在<b>出站</b>。
     * 缺了它就回答不了"该不该开压缩"，判据与推导见
     * {@code engine/docs/07-frame-compression.md} 七节。
     * <p>
     * <b>口径</b>：整帧字节数 = 长度前缀(4) + 类型(1) + 消息体；压缩生效时是<b>压缩后</b>的值
     * （这正是要比的数字）。<b>不含</b> TCP/IP 头、KCP 分片与重传、AEAD 的 nonce/tag ——
     * 所以它与网卡计数会有差距，差距就是下层开销；要算"链路利用率"请用网卡/云监控，
     * 要用它算"压缩省了百分之几"则它是对的（前后两帧的下层开销相同）。
     * <p>
     * <b>调一次 = 一帧</b>（一个收件人一次；广播 N 人就是 N 次）。与
     * {@link #onOutboundFrame} 的"每次响应一次"不同，两者不能相加使用。
     * <p>
     * <b>不计入的情况</b>：收件人会话已关闭（这帧根本没写出去）、以及 UDP ACK / KCP ACK 这类
     * 协议内部帧（它们不经过业务出站路径）。所以它量的是<b>业务响应</b>的出站字节。
     *
     * @param bytes 整帧字节数（{@code > 0}）
     */
    default void onOutboundBytes(int bytes) {
    }

    /**
     * 一条请求完成"分帧 → 交给处理器"这一步。
     * <p>
     * <b>耗时口径</b>：{@code durationNanos} 量的是<b>入站线程上从开始分发到处理器返回</b>的时长。
     * 异步处理器（{@code MessageAsynHandler}）只把任务入队就返回，所以它<b>不包含业务执行时间</b>
     * —— 业务耗时请在业务侧自己埋点（本接口拿不到 actor 邮箱的内部时序）。
     *
     * @param msgType       消息类型
     * @param durationNanos 分发耗时（纳秒）
     * @param success       {@code true} = 处理器返回；{@code false} = 抛异常
     */
    default void onRequestHandled(byte msgType, long durationNanos, boolean success) {
    }

    /**
     * 一条请求被<b>背压拒绝</b>（会话邮箱满 / runtime 已关闭，见 P1-3）。
     * <p>
     * 它是"吞吐被钉死"的精确信号：{@code > 0} 时应加大 {@code ms_session} 额度，
     * 或查下游是不是变慢了。
     */
    default void onRequestRejected() {
    }

    /** 一条会话建立（TCP/WS 连接建立，或 UDP/KCP 数据报建出会话）。 */
    default void onSessionOpened() {
    }

    /** 一条会话关闭（任何原因）。 */
    default void onSessionClosed() {
    }

    /**
     * 一个<b>压缩帧</b>（类型 103）被处理（帧压缩 S1，2026-12-09）。
     * <p>
     * <b>它是灰度期的唯一判据</b>（见 {@code docs/07-frame-compression.md} 第七节）：
     * 客户端开始发压缩后 {@code ok=true} 的计数必须稳定上升，而 {@code ok=false} 必须为 <b>0</b> ——
     * 非 0 说明对端实现有 bug（格式/长度/上限不符），这时不要急着开"强制压缩"。
     *
     * @param ok         {@code true} = 已解压并交给内层类型派发；{@code false} = 被拒（丢帧，不关会话）
     * @param wireBytes  线上整帧字节数（压缩后的）
     * @param plainBytes 解压后字节数；被拒时为 {@code 0}（此时没有可信的明文长度）
     */
    default void onCompressedFrame(boolean ok, int wireBytes, int plainBytes) {
    }

    /**
     * 收到一条<b>未压缩</b>的 CmdPb 请求（帧压缩，2026-12-10）。
     * <p>
     * <b>它替掉的是"服务端强制要求压缩"这个开关</b>（{@code requireCompressedRequests}，判定不做）。
     * 那个方案想要的是"知道还有多少流量没走压缩"，但手段是<b>丢弃</b>明文请求 —— 而它无法对心跳
     * （6 字节，压完按 {@code +5} 判据必然回落明文）生效，一旦配上就是
     * "心跳失败 → 空闲踢出 → 玩家规律性掉线"。用指标达成同一个目标，行为零变化。
     * <p>
     * <b>怎么读</b>（与 {@link #onCompressedFrame} 一起看）：
     * <ul>
     *   <li>{@code cleartext > 0} 且 compressed 恒 0 → 压缩根本没启用；</li>
     *   <li>两者都在涨 → 正在灰度，比例就是升级率；</li>
     *   <li>{@code cleartext} 趋于 0 → 全部客户端已升级（这时才谈得上"收益已到位"）；</li>
     *   <li>{@code cleartext} 长期不降 → 那批客户端不值得为它开压缩，别再投入。</li>
     * </ul>
     * <b>只统计 CmdPb 族（类型 2/4）</b>：心跳、admin、认领帧本来就不该压缩，
     * 把它们算进来会让这个比例永久偏高、失去判读价值。
     *
     * @param msgType 消息类型（只会是 2 或 4）
     */
    default void onCleartextCmdPbRequest(byte msgType) {
    }
}
