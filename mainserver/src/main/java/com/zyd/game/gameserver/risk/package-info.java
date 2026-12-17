/**
 * 风控：在指令热路径上做<b>本地、快速</b>的限制判断，把「算分」留在别处。
 *
 * <p><b>定位</b>：风控的「执行点」。风险评分、资源流向图、联盟关联这些重分析由独立的风控服务
 * （或离线任务）异步完成，把结果（档位、白名单、处置）写进缓存；本包只读缓存做判断，
 * 不发起任何同步远程调用。
 *
 * <p><b>为什么执行点必须本地</b>：限频在每条指令入口上，一旦同步依赖外部服务，
 * 风控的延迟和可用性就变成了游戏的延迟和可用性。所有入口都是 fail-open：
 * 拿不到数据就放行。
 *
 * <p><b>核心类型</b>：
 * <ul>
 *   <li>{@link com.zyd.game.risk.RiskLevel}：L0~L6 处置阶梯，默认落 L2 限频而不是封号；</li>
 *   <li>{@link com.zyd.game.risk.ThrottleService}：决策入口（白名单 → 档位 → 令牌桶）；</li>
 *   <li>{@link com.zyd.game.risk.CommandThrottle}：按 (玩家, 指令) 的令牌桶；</li>
 *   <li>{@link com.zyd.game.risk.ThrottleConfig} / {@link com.zyd.game.risk.ThrottleRule}：
 *       基准规则 + 档位衰减系数；</li>
 *   <li>{@link com.zyd.game.risk.RiskWhitelist} / {@link com.zyd.game.risk.WhitelistEntry}：
 *       压测等免限制白名单，绑定环境与过期时间。</li>
 * </ul>
 *
 * <p><b>并发</b>：配置、白名单不可变；{@link com.zyd.game.risk.CommandThrottle} 内部加锁，
 * 可跨线程共享。纯策略类型在 {@code risk} 模块中，本包只保留与引擎/存储耦合的执行点。
 */
package com.zyd.game.gameserver.risk;
