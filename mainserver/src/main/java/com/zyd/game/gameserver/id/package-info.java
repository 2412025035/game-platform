/**
 * ID 生成：把「用哪个生成器」收成一处（{@code IdGeneratorProvider}）。
 *
 * <p><b>定位</b>：账号 id、用户 id、区服 id 等序列的入口。底层是外部的 {@code IdGenerator}
 * （DB 自增表 + 步长缓存），本包只负责按名字取到对应实例。
 *
 * <p><b>依赖方向</b>（实测）：无内部依赖，叶子包。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>生成器名字不可混用</b>：账号用 {@code ACCOUNT_ID_GENERATOR}；
 *       <b>玩家 id 不走本包的表</b> —— 它由 {@code ZoneUserIdAllocator} 按
 *       {@code originZoneId * 10_000_000 + seq} 发（号段表 {@code resource.zone_user_seq}）。
 *       旧的 {@code user4zone<N>}（{@code IdGeneratorW}）已退役：它发的是 6 位数，
 *       无法被 {@code ZoneUserIdCodec} 反解，登录会在区服归属校验处失败；</li>
 *   <li>id 的<b>分配</b>不等于<b>落库</b>：{@code UserLoginParam4Test} 里是「先发号再 insert」，
 *       中间失败会留下空洞（可接受），但反过来「先 insert 再发号」会写出重复主键；</li>
 *   <li>不要在热路径上频繁取生成器实例：它是缓存过的，但每次 {@code nextId()} 都可能触发一次
 *       步长段的 DB 交互（取决于实现），压测时要留意这块的延迟。</li>
 * </ul>
 */
package com.zyd.game.gameserver.id;
