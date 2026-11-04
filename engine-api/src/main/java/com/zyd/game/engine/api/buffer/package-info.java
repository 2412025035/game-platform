/**
 * 字节缓冲：{@link com.zyd.game.engine.api.buffer.MyByteBuffer} —— 我给编解码提供的字节读/写视图。
 *
 * <p>
 * <b>为什么单独一个包</b>：它出现在几乎所有协议层的公开签名里
 * （{@code MessageCreator.createReq(MyByteBuffer)}、{@code CmdPbCodecs} 的入参、
 * {@code AbstractInboundHandler} 的切包结果），是契约层里被引用最多的类型之一。
 * 2026-10-10 之前它挂在 {@code util} 下；2026-10-13 拆契约层时单独成包 ——
 * 判据是"它属于协议契约，不属于杂项工具"（{@code util} 剩下的都是文件/进程/字符串杂项，
 * 其中 {@code YamlHelper} 还要读文件，不该跟着契约层走）。
 *
 * <p>
 * <b>与 {@code ByteBuf} 的关系</b>：本类<b>包装</b> Netty 的 {@code ByteBuf} 而不是替换它，
 * 所以契约层必须 {@code requires transitive io.netty.buffer} —— 想彻底去掉这个依赖
 * 得换掉缓冲实现（那是另一个量级的改动，当前没有需求）。
 */
package com.zyd.game.engine.api.buffer;