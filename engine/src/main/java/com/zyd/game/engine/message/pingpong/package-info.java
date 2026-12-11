/**
 * 心跳消息：{@link com.zyd.game.engine.api.message.pingpong.PingPongRequest} /
 * {@link com.zyd.game.engine.api.message.pingpong.PingPongResponse}，以及 PB / JSON
 * 两条路径的实现（{@code PingPongRequest_FromPB} / {@code PingPongRequest_FromJson} /
 * {@code PingPongResponse_ToPB} / {@code PingPongResponse_ToJson}）与
 * {@link com.zyd.game.engine.message.pingpong.PingPongMessageCreator}。
 *
 * <p>
 * <b>为什么这里是"一种组合一个类"，而 Cmd 那边不是</b>：Cmd 承载业务载荷，4 种线格式的抄本
 * 改错一处<b>不会编译失败</b>，只会让 cmd 与载荷边界错位，所以那边收敛成"两个轴 + 一个注册表"。
 * 心跳只有时间戳，抄本的风险小得多，因此保留直白写法。这条差异是<b>有意的</b>，
 * 判据见 {@code game-platform/engine/copilot-instructions.md} §十一。
 *
 * <p>
 * <b>依赖方向</b>：{@code message.pingpong -> message}、{@code -> util}。
 * {@code Constant} 是本包内部的常量类（包级可见）。
 */
package com.zyd.game.engine.message.pingpong;
