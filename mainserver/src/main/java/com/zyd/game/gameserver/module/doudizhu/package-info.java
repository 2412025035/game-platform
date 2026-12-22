/**
 * <b>斗地主房间插件</b>：把 {@code doudizhu} 规则模块接到通用房间框架上。
 *
 * <h2>分层</h2>
 * <ul>
 *   <li>{@code com.zyd.game.doudizhu}：纯规则（牌型、压牌、计分），不认识房间与协议；</li>
 *   <li>{@code games/doudizhu-room}（同一 Java 包，独立 jar）：局面（{@code DdzRound}）
 *       与房间生命周期回调（{@code DoudizhuHandler}），游戏服与跨服房间共用；</li>
 *   <li>本包：协议入口（{@code DoudizhuListeners}）与启动注册（{@code DoudizhuExtension}），
 *       依赖引擎与 User / Session，只属于游戏服；</li>
 *   <li>{@code com.zyd.game.misc.room.core}：通用的座位、阶段、计时器与结算。</li>
 * </ul>
 *
 * <h2>状态放在哪</h2>
 * {@code GameHandler} 实例被所有同类房间共用，所以一局的牌一律存在
 * {@code GameContext#state()}（每房一份），不放在 handler 的字段里。
 */
package com.zyd.game.gameserver.module.doudizhu;
