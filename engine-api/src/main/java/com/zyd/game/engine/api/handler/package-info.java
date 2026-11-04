/**
 * 消息处理器契约：我把它定为"协议实现方"的扩展点 —— {@code MessageHandler} 基类、
 * {@code MessageAsynHandler}（按会话串行处理）。
 *
 * <p>
 * <b>定位</b>：协议实现方的扩展点。处理器只通过 {@code ServerContext} 回包，
 * 因此编译一个处理器不必依赖 Netty 传输 / YAML 配置解析。
 *
 * <p>
 * <b>边界</b>：类型映射枚举（{@code EMessageHandler}）、工厂（{@code MessageHandlerFactory}）
 * 与具体处理器（{@code handler.admin|pingpong|xt}）都在 engine 运行时模块。
 * <b>注意</b>：子类构造器必须声明 {@code GameServerEngine} 形参（工厂按精确签名查找）。
 */
package com.zyd.game.engine.api.handler;