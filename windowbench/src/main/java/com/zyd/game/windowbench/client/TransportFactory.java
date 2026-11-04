package com.zyd.game.windowbench.client;

import java.net.URI;

/**
 * 载体工厂（<b>可替换</b>）：把"用什么协议连"从压测编排里隔离出去。
 * <p>
 * 存在的理由就是用户明确提出的那条约束：<b>连接协议不一定永远是 WebSocket</b>。
 * 框架本身已经把传输分成 {@code transport/tcp}、{@code transport/udp}、
 * {@code transport/websocket} 三套，上面共用同一个消息层 —— 压测端照这个结构切，
 * 换成裸 TCP 时只需要多一个实现类，<b>虚拟玩家、脚本、指标、场景编排一行都不用改</b>。
 *
 * <pre>
 * 载体工厂（本接口）   WebSocketTransport.Factory / RawTcpTransport.Factory / ...
 *        ↓ 产出
 * 载体                WebSocketTransport / RawTcpTransport / ...      ← 只认 byte[]
 *        ↓ 字节
 * 消息层              MessageCodec（与载体无关）
 *        ↓ 帧
 * 业务层              PbCodec(Protobuf) + VirtualPlayer + PlayerFleet
 * </pre>
 *
 * <h2>为什么是"工厂"而不是"构造函数"</h2>
 * 压测要开成千上万条连接，每条连接都自带线程池会把机器压垮。工厂的职责就是持有
 * <b>跨连接共享</b>的资源（事件循环组、缓冲区），并负责在关闭时把它们回收掉。
 */
public interface TransportFactory extends AutoCloseable {

    /**
     * 协议名（写进报告与日志，让人知道这轮是用什么连的）。
     */
    String protocol();

    /**
     * 目标地址的人类可读描述（例如 {@code ws://127.0.0.1:9100/ws}）。
     */
    String describeTarget();

    /**
     * 建立一条连接并等握手/连接完成。
     *
     * @param sink 收到字节的回调；实现必须保证<b>单线程顺序</b>回调
     *             （上层解码器是有状态的，并发回调会把它搞乱）
     * @throws Exception 连接或握手失败
     */
    Transport open(Transport.ByteSink sink) throws Exception;

    /**
     * 关闭工厂，释放共享资源。必须幂等。
     */
    @Override
    void close();
}
