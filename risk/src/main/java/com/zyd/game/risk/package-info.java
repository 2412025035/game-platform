/**
 * <b>风控共享策略层</b>：只放纯计算，不放 IO。
 *
 * <p><b>定位</b>：登录网关、游戏服与独立风控服务共用的语义。这里回答的是
 * 「档位是什么」「一条指令属于哪类风险」「限频额度怎么算」「快照长什么样」，
 * 而不是「现在谁被封了」（那是风控服务的状态）。
 *
 * <h2>放什么</h2>
 * <ul>
 *   <li>档位与模块开关：{@link com.zyd.game.risk.RiskLevel}、{@link com.zyd.game.risk.Feature}；</li>
 *   <li>指令风险分类：{@link com.zyd.game.risk.CommandType}、{@link com.zyd.game.risk.CommandClass}；</li>
 *   <li>限频：{@link com.zyd.game.risk.ThrottleRule}、{@link com.zyd.game.risk.ThrottleConfig}、
 *       {@link com.zyd.game.risk.CommandThrottle}、{@link com.zyd.game.risk.ThrottleService}；</li>
 *   <li>白名单：{@link com.zyd.game.risk.WhitelistEntry}、{@link com.zyd.game.risk.RiskWhitelist}；</li>
 *   <li>特征与评分：{@link com.zyd.game.risk.RiskFactSink}、{@link com.zyd.game.risk.RiskFactAggregator}、
 *       {@link com.zyd.game.risk.RiskScoringRules}、{@link com.zyd.game.risk.RiskScore}；</li>
 *   <li>快照编解码：{@link com.zyd.game.risk.RiskSnapshot}、{@link com.zyd.game.risk.RiskSnapshotCodec}；</li>
 *   <li>纯分析器：{@link com.zyd.game.risk.AllianceLinkageAnalyzer}、
 *       {@link com.zyd.game.risk.OnlineConcurrencyAnalyzer}。</li>
 * </ul>
 *
 * <h2>不放什么（越界就是设计退化）</h2>
 * 不持有 User / Session / 数据库 / Redis；不建单例；不做调度；不读墙上时钟
 * （需要「现在」时由调用方传参）。执行点（本地令牌桶、读快照）留在各自进程，
 * 决策与状态归风控服务。
 *
 * <p><b>并发</b>：配置与快照类型不可变；有状态的（{@link com.zyd.game.risk.CommandThrottle}、
 * {@link com.zyd.game.risk.RiskFactAggregator}）内部加锁，可跨线程共享。
 */
package com.zyd.game.risk;
