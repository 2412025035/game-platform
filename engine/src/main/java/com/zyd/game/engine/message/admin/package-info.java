/**
 * 管理消息：{@link com.zyd.game.engine.api.message.admin.AdminRequest} /
 * {@link com.zyd.game.engine.api.message.admin.AdminResponse} 及它们的 PB 形式
 * （{@link com.zyd.game.engine.message.admin.AdminRequest_PB}、
 * {@link com.zyd.game.engine.message.admin.AdminMessageCreator}）。
 *
 * <p>
 * <b>依赖方向</b>：{@code message.admin -> message}（最外层头与创建器接口）、{@code -> util}。
 *
 * <p>
 * <b>载荷格式</b>：管理命令同时支持 Protobuf 与 JSON 两条路径，走哪条由
 * {@code MessageTypes} 里的类型字节决定 —— 因此同一件事有两个实现类，
 * 改字段时<b>两处都要看</b>。
 */
package com.zyd.game.engine.message.admin;
