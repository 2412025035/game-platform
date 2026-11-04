/**
 * 扩展消息契约：我把 {@code CmdRequest} / {@code CmdResponse} 两个基类、
 * {@code CmdWireMode} × {@code CmdPayloadFormat}（两个正交的线格式轴）、
 * {@code CmdPbRequest} / {@code CmdPbResponse}，以及 {@code CmdUtil}（发响应的便捷方法）。
 *
 * <p>
 * <b>两个正交的轴</b>（改这里之前先看各自的类注释）：
 * <ul>
 * <li>{@code CmdWireMode}：帧内是否带序号（决定消息类型字节与 4 字节序号字段）；</li>
 * <li>{@code CmdPayloadFormat}：载荷是 Protobuf 二进制还是 JSON 文本（决定 cmd 长度前缀宽度
 * 与解析 / 序列化方式）。</li>
 * </ul>
 *
 * <p>
 * <b>边界</b>：具体的组帧与解析实现（{@code AbstractCmdPb*}、{@code CmdPbCodecs}、
 * {@code CmdPbMessageMapping}、{@code CmdPb*MessageCreator}、{@code CmdPbWith|WithoutSeq*}
 * 的请求 / 响应实现）都在 engine 运行时模块。
 */
package com.zyd.game.engine.api.message.cmd;