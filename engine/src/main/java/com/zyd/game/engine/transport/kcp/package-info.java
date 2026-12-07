/**
 * KCP 传输：在 UDP 之上提供<b>可靠有序</b>的帧通道（帧同步用），与裸 UDP 的最新优先
 * （状态同步用）互补。
 *
 * <h2>定位</h2>
 * 引擎的<b>传输实现包</b>（对外导出）。对外契约只有三类：
 * <ul>
 *   <li>{@link com.zyd.game.engine.transport.kcp.KcpNettyEngine} —— 端点引擎（由
 *       {@code transport.yaml} 的 {@code transportEngines[].className} 反射创建）；</li>
 *   <li>{@link com.zyd.game.engine.transport.kcp.KcpConnection} —— 一条连接的稳定门面
 *       （压测端与将来“分进程/分机器”的客户端也用它）；</li>
 *   <li>{@link com.zyd.game.engine.transport.kcp.KcpConfig} /
 *       {@link com.zyd.game.engine.transport.kcp.KcpParameters} —— 端点参数的 YAML 形状与
 *       已校验值。</li>
 * </ul>
 *
 * <h2>依赖方向</h2>
 * <ul>
 *   <li>向下依赖 {@code transport}（DatagramChannel 绑定、共享 EventLoop、入站基类）与
 *       {@code session}（会话表、空闲检测、事件订阅）；</li>
 *   <li>横向复用 {@code transport.udp} 的认领协议与登记表（{@code UdpClaimProtocol} /
 *       {@code UdpClaimRegistry}）—— 两条 UDP 家族通道共用同一套“身份来自可靠通道”的规则；</li>
 *   <li>算法实现在 {@code transport.kcp.internal}（vendored，<b>不导出</b>）。</li>
 * </ul>
 * <b>反向依赖不允许</b>：{@code transport.udp} / {@code transport.tcp} 不得 import 本包。
 *
 * <h2>边界（使用者必须知道的三条）</h2>
 * <ol>
 *   <li><b>明文（默认）</b>：TLS 只在 TCP/WS 上生效；配 {@code tls} 块在 KCP 端点上是启动期失败。
 *       KCP 端点的加密用 {@code kcp.aead}（AES-256-GCM，默认关闭、配了就必须生效）。</li>
 *   <li><b>一条消息 = 一条引擎帧</b>：客户端每次 {@code send} 必须正好是一条帧
 *       （{@code [4字节长度][1字节类型][消息体]}）。KCP 负责可靠有序，不负责帮你分帧。</li>
 *   <li><b>必须认领</b>：KCP 会话没有自己的登录，凭证由可靠通道的业务登录签发；
 *       未认领的会话只放行认领帧，其余消息丢弃并计数。</li>
 * </ol>
 *
 * <h2>并发约定</h2>
 * KCP 状态只在端点 Channel 的 EventLoop 上访问（入站、定时器、业务发送都投递到那里）。
 * 会话表是并发的（关闭发生在别的线程），用条件操作维护。
 */
package com.zyd.game.engine.transport.kcp;
