/**
 * 最底层的通用工具：字符串判空、摘要（MD5）、前置校验、<b>结构化日志的形状</b>。
 *
 * <h2>这个包为什么存在</h2>
 * 它替换了借来的 {@code 旧构件 utils}（未声明许可证，不可再分发）。
 * 原来实际只用到四个方法，其余能力（zip、加密、JSON、监控上报……）在本工程里从未被调用，
 * 却通过传递依赖把监控、容器运行时、JSON、指标上报等一整条栈带进了每个模块的 classpath。
 *
 * <h2>结构化日志（2026-11-04 加）</h2>
 * {@link com.zyd.game.base.util.Logs} / {@link com.zyd.game.base.util.LogSink} /
 * {@link com.zyd.game.base.util.LogLevel} 只负责「把一条日志变成稳定的形状」：
 * 事件名（小写点分，是监控大板的聚合键）+ 字段（有序、可转义、{@code null} 不丢）。
 * <b>本包不输出</b> —— 真正的输出（log4j2 / slf4j / 采集 agent）由组合根实现 {@code LogSink}。
 * 这样同一份字段既能给日志框架、也能给用例断言、也能给看板，三处不会各写一套拼接。
 *
 * <h2>三条使用边界</h2>
 * <ul>
 *   <li><b>只用 JDK</b>：本包不允许 import 任何第三方类型。理由见 {@code base-util/pom.xml} ——
 *       它是最底层，任何依赖都会被所有上层继承；日志之所以是「形状 + 出口接口」而不是直接调
 *       slf4j，也是这条边界的结果；</li>
 *   <li><b>无状态、线程安全</b>：全部是纯静态函数或不可变值，不持有可变状态，
 *       因此可以在任意线程（包括 Netty IO 线程与 actor 邮箱）上并发调用；</li>
 *   <li><b>不做"聪明的事"</b>：判空不 trim、不把空白当空；摘要不缓存 MessageDigest 实例
 *       （{@code MessageDigest} 不是线程安全的，缓存就必须加锁或 ThreadLocal，
 *       而这里的调用频率不足以支撑那份复杂度 —— 管理命令鉴权是每连接一次的量级）。</li>
 * </ul>
 */
package com.zyd.game.base.util;