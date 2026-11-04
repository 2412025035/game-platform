/**
 * 心跳处理器：{@link com.zyd.game.engine.handler.pingpong.PingPongMessageHandler}。
 *
 * <p>
 * <b>为什么单独一个包</b>：心跳是最短的一条链路（收到就回），把它与 Cmd 请求链路分开，
 * 避免"改心跳"时要在几百行的请求处理器里翻找；也让它成为一条<b>最小可用的链路样板</b>
 * （接上传输层、会话、消息层即可跑通）。
 *
 * <p>
 * <b>依赖方向</b>：{@code handler.pingpong -> handler}（基类）、{@code -> message.pingpong}、
 * {@code -> session}、{@code -> 门面包}。
 */
package com.zyd.game.engine.handler.pingpong;
