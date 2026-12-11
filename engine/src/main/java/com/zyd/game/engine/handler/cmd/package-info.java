/**
 * Cmd 消息处理器：按线格式分成"带序号"与"不带序号"两条链路。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.handler.cmd.CmdPbMessageHandler}（公共骨架）、
 * {@link com.zyd.game.engine.handler.cmd.CmdPbWithoutSeqMessageHandler}、
 * {@link com.zyd.game.engine.handler.cmd.CmdPbWithSeqMessageHandler}。
 *
 * <p>
 * <b>两条链路为什么是两个类型</b>：序号字段只存在于 {@code WITH_SEQ} 帧里。用<b>类型</b>
 * 而不是构造参数区分，"在无序号帧上读序号"就编译不过。协议层两个轴与注册表的完整判据见
 * {@code game-platform/engine/copilot-instructions.md} §十一（改协议前必读）。
 *
 * <p>
 * <b>依赖方向</b>：{@code handler.cmd -> handler}、{@code -> message.cmd}、
 * {@code -> extension.request}、{@code -> session}、{@code -> config}、{@code -> util}、
 * {@code -> log}、{@code -> 门面包}。
 *
 * <p>
 * <b>边界（改前先读代码，这里有一条容易记错的语义）</b>：带序号链路当前<b>恒写 seq=0</b>；
 * 收到的客户端序号与服务端期望值不同时，处理是<b>记警告 + 断开该连接</b>
 * （{@code SessionCloseReason.ILLEGAL_REQUEST}）。而"服务端期望值"由序号生成器给出，
 * 默认生成器恒返回 0 —— 所以这一步实际是"客户端必须发 0"，<b>不是</b>乱序/重放检测。
 * 把它当成重放保护去调参会得出错误结论。
 */
package com.zyd.game.engine.handler.cmd;
