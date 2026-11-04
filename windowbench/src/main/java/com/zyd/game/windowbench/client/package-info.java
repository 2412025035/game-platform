/**
 * 与服务端通信的客户端：载体（可替换）、消息层、业务编码层，以及把三者缝起来的连接。
 *
 * <h2>三层，各管一件事</h2>
 * <ul>
 *   <li><b>载体</b>：{@link com.zyd.game.windowbench.client.Transport} 只认 {@code byte[]}，
 *       不认识任何协议细节；{@link com.zyd.game.windowbench.client.TransportFactory} 持有跨连接共享的资源
 *       （事件循环组），{@link com.zyd.game.windowbench.client.TransportSelector} 是换协议的唯一落点。
 *       现有实现：{@code WebSocketTransport}（共享事件循环组）、{@code UdpTransport}（一个本地端口
 *       = 引擎侧一个会话）、{@code LoopbackTransport}（内存回环，可强制半包/断连）；</li>
 *   <li><b>消息层</b>：{@link com.zyd.game.windowbench.client.MessageCodec} 负责帧编解码与流式拆包
 *       （粘包/半包），与载体无关；</li>
 *   <li><b>业务编码层</b>：{@link com.zyd.game.windowbench.client.PbCodec} 做 cmd 与 Protobuf 类的映射，
 *       {@link com.zyd.game.windowbench.client.ProtoAssets} 定位描述符集合与 cmd 映射。</li>
 * </ul>
 * <p>
 * 最上层 {@link com.zyd.game.windowbench.client.GameServerConnection} 做请求响应关联、超时与断连失败。
 * 用 {@code open(factory)} 建连接，不要自己按顺序 set 三段 —— 接线顺序错了只会在第一条响应超时上暴露。
 *
 * <h2>为什么主代码零 engine 依赖</h2>
 * <p>
 * 本包刻意不依赖 engine：engine 只在 test 作用域出现，用于「本压测端 ↔ 自有引擎」的线格式兼容用例。
 * 一旦主代码引入 engine，就等于放弃「载体可替换」，也再不能脱离网络单测。改这里之前先想清楚
 * 新增的东西属于「线上字节契约」还是「本工具的便利」—— 后者不该进来。
 *
 * <h2>并发约定</h2>
 * <p>
 * 回调跑在 Netty 的 IO 线程上（{@code WebSocketTransport} 共享事件循环组，一个组服务所有连接）：
 * 上层不得在回调里做阻塞工作，只做投递。{@code GameServerConnection} 的等待侧是调用方线程，
 * 两边的交接靠它内部完成，不要在外面再包一层锁。
 */
package com.zyd.game.windowbench.client;
