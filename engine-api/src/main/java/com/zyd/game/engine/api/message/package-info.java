/**
 * 消息模型与编解码抽象（契约层）：帧头、消息类型、请求/响应公共抽象。我只放与协议族无关的部分。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.api.message.MessageTypes}（消息类型字节）/
 * {@link com.zyd.game.engine.api.message.Request} 与
 * {@link com.zyd.game.engine.api.message.Response}（最外层
 * {@code [4字节总长][1字节类型]} 头的读写）/
 * {@link com.zyd.game.engine.api.message.MessageCreator} 与
 * {@link com.zyd.game.engine.api.message.AbstractMessageCreator}（把消息编成字节的抽象）/
 * {@link com.zyd.game.engine.api.message.MessageUtil}。
 *
 * <p>
 * <b>与运行时模块的分工</b>：本包只放与具体协议族无关的部分。各协议族
 * （{@code message.admin} / {@code message.pingpong} / {@code message.cmd}）的
 * <b>具体编解码实现</b>（{@code *_FromPB} / {@code *_ToJson} / {@code CmdPbCodecs} /
 * {@code MessageHandlerFactory}）留在 engine 运行时模块 ——
 * 它们要读配置、要反射、要碰 Netty，属于实现。
 * <p>
 * 判据：消费方需要知道消息长什么样的类型在本包；需要把字节变成消息的实现不在本包。
 * 唯一的例外是 {@code Request} / {@code Response}：它们自己就负责帧头的读写 ——
 * 那是所有协议族共用的最外层格式，不含任何族的语义。
 *
 * <p>
 * <b>依赖方向</b>：{@code message -> buffer}（字节缓冲）、{@code -> constants}（帧宽度常量）。
 * 本包<b>不依赖</b>引擎运行时，也不依赖 actor。
 */
package com.zyd.game.engine.api.message;