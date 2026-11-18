/**
 * 通用工具：与本模块业务无关的小工具，以及文件格式解析。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.util.CopyAndClearList}（无锁的"复制并清空"）、
 * {@link com.zyd.game.engine.util.RuntimeUtil}（进程 PID / JVM 名）、
 * {@link com.zyd.game.engine.util.ChannelIpHelper}（从 Netty Channel 取客户端 IP）、
 * {@link com.zyd.game.engine.api.buffer.MyByteBuffer}（编解码用的字节缓冲），
 * 以及文件格式工具 {@link com.zyd.game.engine.util.XmlHelper} /
 * {@link com.zyd.game.engine.util.YamlHelper} /
 * {@link com.zyd.game.engine.util.PathHelper}。
 *
 * <p>
 * <b>为什么 {@code buffer} 包没有了</b>：{@code MyByteBuffer} 原来是一个单类包，
 * 2026-10-10 并入本包。它出现在公开签名里（{@code CmdPbCodecs} 的入参），
 * 因此不能收窄可见性。
 *
 * <p>
 * <b>依赖方向</b>：{@code util -> log}（{@code YamlHelper} 报告"配了但没读"的键）。
 * 除门面包外本包不被反向依赖，是事实上的低层。
 *
 * <p>
 * <b>已知缺口</b>：{@code ChannelIpHelper.checkIPString} 不做正则校验，IPv6 地址会被截断到 15 字符 ——
 * 外部的原实现如此，改它会改日志内容，需单独决策（见 {@code ChannelIpHelper} 的类注释）。
 */
package com.zyd.game.engine.util;
