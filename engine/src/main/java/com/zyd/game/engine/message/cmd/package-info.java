/**
 * Cmd 消息层：客户端与服务器之间的<b>字节契约</b>。
 *
 * <p>
 * <b>改动前必读</b>：{@code game-platform/engine/copilot-instructions.md} §十一（两个轴 + 一个注册表）。
 * 四件事各有唯一修改点：
 * <ul>
 * <li>序号字段宽度、消息类型字节、要不要序号 →
 * {@link com.zyd.game.engine.api.message.cmd.CmdWireMode}；</li>
 * <li>cmd 长度前缀宽度、载荷解析与序列化 →
 * {@link com.zyd.game.engine.api.message.cmd.CmdPayloadFormat}；</li>
 * <li>帧内字段的读写顺序与长度算法 →
 * {@link com.zyd.game.engine.message.cmd.AbstractCmdPbRequest}（读）/
 * {@link com.zyd.game.engine.message.cmd.AbstractCmdPbResponse}（写）；</li>
 * <li>{@code (帧格式, 载荷格式) -> 实现} 的配对 →
 * {@link com.zyd.game.engine.message.cmd.CmdPbCodecs}；
 * {@code cmd -> 下行消息类名} → {@link com.zyd.game.engine.message.cmd.CmdPbMessageMapping}。</li>
 * </ul>
 *
 * <p>
 * <b>长度算法与写出算法必须在同一个类里</b>（{@code AbstractCmdPbResponse}）：
 * {@code estimateDataLength()} 算出外层 {@code [4字节总长]}，{@code writeTo} 写出的字节数
 * 必须与之相等，不一致时帧会被截断或吃掉下一条报文，而对端只会"卡住等剩余字节"。
 *
 * <p>
 * <b>依赖方向</b>：{@code message.cmd -> message}、{@code -> util}、{@code -> session}、
 * {@code -> config}、{@code -> 门面包}。
 *
 * <p>
 * <b>客户端不复用本包</b>：{@code CmdPbCodecs} 与 {@code CmdPbMessageMapping} 是服务端内部件
 * （不导出为对外 API）；压测端（windowbench）自带一份等价实现，两端一致性由
 * {@code EngineWireCompatibilityTest} 与 {@code EngineWebSocketRoundTripTest} 守住。
 */
package com.zyd.game.engine.message.cmd;
