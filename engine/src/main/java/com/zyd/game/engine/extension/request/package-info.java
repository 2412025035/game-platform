/**
 * Cmd 请求分发：把"cmd → 方法"的映射装进扩展，并按请求类型把请求派给监听器。
 *
 * <p>
 * <b>命名</b>：2026-10-10 重排前本包叫 {@code extension.listen}，但 "listen" 不是功能名 ——
 * 它实际做的是<b>分发</b>：{@link com.zyd.game.engine.extension.request.CmdRequestDispatcher}
 * 解析注解后把请求派给 {@link com.zyd.game.engine.api.extension.request.CmdRequestListener}，
 * 请求类型由 {@link com.zyd.game.engine.api.extension.request.CmdRequestType} 区分。
 *
 * <p>
 * <b>依赖方向</b>：{@code extension.request -> extension}（注册进扩展）、
 * {@code -> message.cmd}、{@code -> session}、{@code -> log}、
 * {@code -> api.extension.request}（契约：{@code CmdRequestType} / {@code CmdRequestListener}）。
 *
 * <p>
 * <b>契约侧已搬到 engine-api</b>：{@code CmdRequestType} / {@code CmdRequestListener} 在
 * {@code com.zyd.game.engine.api.extension.request}，{@code ListenCmdPbRequest} /
 * {@code CmdPbRequestListener} 在 {@code ...api.extension.request.pb}。
 * 本包只留分发器 {@code CmdRequestDispatcher}（它依赖运行时的扩展管理器）。
 *
 * <p>
 * <b>失败语义</b>：方法签名与请求类型不兼容时，<b>创建监听器就失败</b>并记日志，
 * 不推迟到运行期 —— 推迟的表现是"请求发出去没人回"，从日志上看不出是哪一层。
 */
package com.zyd.game.engine.extension.request;
