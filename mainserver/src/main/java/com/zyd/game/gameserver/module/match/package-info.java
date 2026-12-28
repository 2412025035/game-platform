/**
 * <b>游戏服侧通用匹配流程</b>：把跨服 {@code match.found} 转成建房与进房路由，并处理匹配请求/回执。
 *
 * <h2>职责</h2>
 * <ul>
 *   <li>{@link com.zyd.game.gameserver.module.match.MatchExtension}：启动期装配，依赖
 *       {@code RoomRuntime} 的房型表，位于房间扩展之后、入站操作冻结之前；</li>
 *   <li>{@link com.zyd.game.gameserver.module.match.MatchFlowService}：幂等调用 {@code room.create}，
 *       维护玩家到房间/路由/租约代次的绑定，并推送 {@code 2_103}/{@code 2_104}；</li>
 *   <li>{@link com.zyd.game.gameserver.module.match.MatchCommandListeners}：{@code 2_5}/{@code 2_6}
 *       匹配请求与取消入口；</li>
 *   <li>{@link com.zyd.game.gameserver.module.match.PeerMatchOperation}：接收跨服通道 C 的
 *       {@code match.found} 通知。</li>
 * </ul>
 *
 * <h2>边界</h2>
 * 本包不实现匹配裁决（在跨服 {@code match} purpose），也不持有房间状态（在 {@code room} 或本地房间框架）；
 * 只负责游戏服侧的路由、绑定与客户端通知。依赖方向：本包 → {@code module.room} / 跨服 RPC / 引擎 User 与会话。
 */
package com.zyd.game.gameserver.module.match;
