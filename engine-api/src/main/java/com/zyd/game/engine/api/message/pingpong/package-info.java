/**
 * 心跳消息模型：{@code PingPongRequest} / {@code PingPongResponse}。我单列一个包：它必须是最快的一条路径。
 *
 * <p>
 * <b>边界</b>：编解码实现（{@code PingPongMessageCreator}、{@code PingPongRequest_FromPB} /
 * {@code _FromJson}、{@code PingPongResponse_ToPB} / {@code _ToJson}）与 JSON 常量
 * （{@code Constant}，包内可见、只被实现类使用）都在 engine 运行时模块。
 */
package com.zyd.game.engine.api.message.pingpong;