/**
 * 管理消息模型：{@code AdminRequest} / {@code AdminResponse}。我把模型留在契约层、把编解码留在运行时。
 *
 * <p>
 * <b>边界</b>：编解码实现（{@code AdminMessageCreator} / {@code AdminRequest_PB}）在
 * engine 运行时模块。{@code AdminRequest} 的构造器放宽到 {@code protected}、
 * {@code AdminResponse} 的构造器放宽到 {@code public}，都是"实现搬到另一个模块"的必然结果。
 */
package com.zyd.game.engine.api.message.admin;