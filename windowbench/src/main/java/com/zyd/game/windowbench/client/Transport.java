package com.zyd.game.windowbench.client;

/**
 * 与游戏服的连接载体（<b>可替换</b>）。
 * <p>
 * 为什么必须抽象这一层：游戏服当前用的是 WebSocket，但**连接协议不一定永远是 WebSocket**
 * —— 框架本身就把传输分成了 {@code transport/tcp}、{@code transport/udp}、
 * {@code transport/websocket} 三套，上面共用同一个消息层。
 * 所以压测端只应该依赖"能收发字节"这件事，不能依赖"它是 WebSocket"。
 *
 * <pre>
 * 载体层（本接口）    WebSocketTransport / RawTcpTransport / ...
 *        ↓ 搬运字节
 * 消息层             MessageCodec（长度前缀 + 类型 + cmd + 载荷）—— 与载体无关
 *        ↓ 解析
 * 业务层             Protobuf 消息 + 请求/响应关联 + 虚拟玩家
 * </pre>
 *
 * 换载体时，只有实现类变，消息层与业务层零改动 —— 这是这个接口存在的全部意义。
 *
 * <h2>约定</h2>
 * <ul>
 *   <li>{@link #send(byte[])} 只负责把<b>一整段已编码好的字节</b>发出去，
 *       不认识帧结构，也不做分片；</li>
 *   <li>收到的字节通过构造时传入的回调<b>按到达顺序</b>交给上层；
 *       回调可能拿到半条或几条消息（载体不保证边界），拆包是 {@link MessageCodec} 的事；</li>
 *   <li>实现必须在<b>一个线程</b>里顺序回调（Netty 的 EventLoop 天然满足）——
 *       上层解码器是有状态的，并发回调会把它搞乱。</li>
 * </ul>
 */
public interface Transport extends AutoCloseable {

    /**
     * 收到的字节回调。实现必须在单个线程里顺序调用。
     */
    @FunctionalInterface
    interface ByteSink {
        /**
         * @param bytes  收到的字节（实现可以复用同一个数组，上层必须立即消费或拷贝）
         * @param offset 起始偏移
         * @param length 长度
         */
        void accept(byte[] bytes, int offset, int length);
    }

    /**
     * 建立连接（阻塞到握手完成或失败）。
     *
     * @throws Exception 连接失败（网络不可达、握手被拒等）
     */
    void connect() throws Exception;

    /**
     * 发送一段已编码好的字节。
     *
     * @throws IllegalStateException 尚未连接或已关闭
     */
    void send(byte[] data);

    /**
     * 是否已连接且可用。
     * <p>
     * 虚拟玩家靠它判断是否需要重连；因此它必须反映<b>真实</b>状态（对端断开后要变 false），
     * 而不是"我调用过 connect()"。
     */
    boolean isActive();

    /**
     * 关闭连接（幂等）。关闭后 {@link #isActive()} 必须为 false。
     */
    @Override
    void close();
}
