/**
 * <b>斗地主规则层</b>：牌、牌型识别与比较、合法出牌、计分。纯计算，无 IO、无引擎依赖。
 *
 * <h2>放什么</h2>
 * <ul>
 *   <li>牌与牌堆：{@link com.zyd.game.doudizhu.Card}、{@link com.zyd.game.doudizhu.Deck}；</li>
 *   <li>牌型：{@link com.zyd.game.doudizhu.PatternType}、{@link com.zyd.game.doudizhu.CardPattern}；</li>
 *   <li>压牌校验：{@link com.zyd.game.doudizhu.PlayValidator}；</li>
 *   <li>计分：{@link com.zyd.game.doudizhu.GameScorer}。</li>
 * </ul>
 *
 * <h2>不放什么（越界就是设计退化）</h2>
 * 不持有房间、座位、会话或数据库；不推送、不调度；不读墙上时钟、不用 {@link Math#random()}
 * （洗牌随机源由调用方传入）。「谁的回合、倒计时多久、托管怎么出牌」属于房间插件
 * （{@code mainserver} 的 {@code module/doudizhu}），不在这里。
 *
 * <h2>为什么单独成模块</h2>
 * 规则与部署位置无关：本服房间（路径 A）与跨服房间（路径 B）共用同一套判断；
 * 客户端同构校验、GM 复盘、离线模拟也需要它。放进游戏服就等于把规则绑在某个进程上。
 */
package com.zyd.game.doudizhu;
