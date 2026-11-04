/**
 * 扩展请求监听器契约：我只在这里放"类型 → 监听器"的抽象，{@code CmdRequestType} 与
 * {@code CmdRequestListener}（cmd → 监听器的接口）。
 *
 * <p>
 * 分发器 {@code CmdRequestDispatcher}（engine 运行时模块）按 {@code CmdRequestType}
 * 维护独立的监听器表；监听器实例由 {@code CmdRequestType} 自己创建。
 *
 * <p>
 * <b>边界</b>：本包只有"类型 → 监听器"的抽象；具体监听器实现按协议族分到子包
 * （{@code pb} 是 Protobuf 族）。
 */
package com.zyd.game.engine.api.extension.request;