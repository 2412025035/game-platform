/**
 * 协议与运行时常量：{@link com.zyd.game.engine.api.constants.ConfigConst}。我把"协议契约的数值"只留在这一处。
 *
 * <p>
 * <b>内容</b>：帧格式的字节宽度（总长前缀、类型字节、cmd 前缀、序号字段）、
 * Netty 事件循环线程数等 —— 它们是"协议契约"与"运行时约定的数值"，两侧都必须引用同一份定义。
 *
 * <p>
 * <b>为什么从 {@code config} 搬到契约层</b>：{@code config} 包在运行时模块里，因为它装着
 * 读 YAML/系统属性的实现（{@code EngineConfig} 还是启动命令链上的一环）；而本类是纯常量，
 * 且被协议层（{@code message.*}）引用 —— 契约层要是引用 {@code config}，
 * 就会把"读文件"整条链拉进契约层。判据：<b>常量属于契约，读取属于实现。</b>
 *
 * <p>
 * <b>并发约定</b>：全 {@code public static final} 不可变常量，无并发问题。
 * 改这里的数值等于改线格式 —— 两侧（引擎与压测端/客户端）必须同时改，
 * 且 {@code message.cmd} 的字节级用例会挡住单边改动。
 */
package com.zyd.game.engine.api.constants;