/**
 * <b>区服/合服单元的配置快照</b>：从资源库读出来、只读、热更时整体替换的那一部分。
 *
 * <p><b>与 {@code com.zyd.game.gameserver.zone} 的分工</b>：
 * <ul>
 *   <li>本包 = <b>配置</b>（{@code ZoneConfig} / {@link com.zyd.game.gameserver.zone.config.ZoneResourceConfig} /
 *       {@link com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot} / 合服记录 / 心跳快照 /
 *       {@link com.zyd.game.gameserver.zone.config.UserDbRouteTable} / 节点目录）。
 *       全部来自库、构造后不再改；</li>
 *   <li>{@code zone} 包 = <b>运行期对象</b>（在线用户、服级变量、监听器、心跳）。
 *       它持有本包的配置，反过来不成立。</li>
 * </ul>
 * 分开的理由：配置要能被热更整体替换，而运行期对象不能 —— 混在一起时"替换配置"很容易变成
 * "顺手改了运行期状态"，而那种改动没有日志。
 *
 * <p><b>为什么不再有 {@code ZoneResourceView} 接口</b>：那个接口是为了"配置可以来自不同实现"
 * 而留的；2026-12-01 拍平后本模块只有 {@link com.zyd.game.gameserver.zone.config.ZoneResourceConfig}
 * 一个实现，多一层接口只让"到底哪个类型"需要回头查两次。
 *
 * <p><b>几条不许改的口径</b>（改了就静默算错，详见各类 javadoc）：
 * 开服天数以"当天 08:00"跨天；是否在运行期/展示期用配置里的库时间（{@code NOW()}）而不是本机时钟。
 *
 * <p><b>旧分片模型已彻底删除（Stage 5 A2，2026-12-02）</b>：
 * {@code IdRange} / {@code UserIdRangeIndex} 与 {@code ZoneResource.UserIdRanges} /
 * {@code UserDbRegexNames} 两列一起消失。新模型里 {@code userId = originZoneId * 10_000_000 + seq}，
 * 原始区号直接由 id 解出（{@link com.zyd.game.gameserver.zone.config.ZoneUserIdCodec#originZoneIdOf(long)}），
 * 玩家库别名走 {@link com.zyd.game.gameserver.zone.config.UserDbRouteTable}，
 * 「userId 属于哪个单元」走 {@code ZoneTopologySnapshot#unitIdOfUser(long)}。
 * 守卫用例见 {@code LegacyShardingRemovalTest}。
 */
package com.zyd.game.gameserver.zone.config;
