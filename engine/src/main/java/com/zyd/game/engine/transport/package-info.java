/**
 * 传输层骨架：抽象引擎、入站处理器基类、传输层管理器。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.transport.AbstractTransportEngine}
 * （启动/关闭 Netty 事件循环组、下行写出，本身是
 * {@link com.zyd.game.engine.api.core.Command}）、
 * {@link com.zyd.game.engine.transport.AbstractInboundHandler}
 * （粘包/分包、消息分发、会话生命周期）、
 * {@link com.zyd.game.engine.transport.TransportEndpoint}
 * （一个端点的规格：端口 + 可选 TLS；引擎不再反查配置）、
 * {@link com.zyd.game.engine.transport.TransportManager}
 * （传输层管理器：创建具体引擎并挂进自己的命令链，处理器通过
 * {@code GameServerEngine.getTransportManager()} 用它发响应）。
 * 两种具体实现在子包：{@code transport.tcp} / {@code transport.websocket}；
 * TLS 的配置与上下文构造在 {@code transport.tls}。
 *
 * <p>
 * <b>命名（2026-10-12 已改）</b>：本类原名 {@code TCPTransport}，但它管的是
 * <b>传输引擎</b>而不是"自己是 TCP" —— 除了创建引擎的那一处，其余方法对引擎类型无感。
 * 已改名为 {@code TransportManager}，门面方法同步改成
 * {@code GameServerEngine.getTransportManager()}（改名同时核实到：创建引擎目前
 * <b>硬编码</b> {@code TCPNettyEngine}，{@code engine.yaml} 的 {@code transportEngine.className}
 * 仍是死配置，{@code WebSocketNettyEngine} 这条路径不可达 —— 详见 {@code TransportManager}
 * 的类注释）。
 *
 * <p>
 * <b>依赖方向</b>：{@code transport -> session}、{@code -> message}、{@code -> handler}、
 * {@code -> core}、{@code -> config}、{@code -> transport.tls}、{@code -> util}、
 * {@code -> log}、{@code -> 门面包}；
 * {@code <-> transport.tcp|websocket}（骨架与实现互相引用，属预期）。
 *
 * <p>
 * <b>边界</b>：具体传输引擎由 {@code transport.yaml} 的 {@code transportEngines}
 * <b>列表</b>按类名 + 端口逐项配置（2026-10-14 起支持同时启用多个，例如 TCP 与 WebSocket
 * 各绑一个端口），类名写错或端口重复时失败发生在<b>启动期</b>而不是编译期。
 * <b>要不要 TLS 也是逐端点</b>的（{@code transportEngines[].tls}，2026-10-14 晚）：
 * 不写 = 明文（默认），写了 = 该端点加密，证书配错在启动期失败 —— 不存在"配了 TLS 实际跑明文"。
 */
package com.zyd.game.engine.transport;
