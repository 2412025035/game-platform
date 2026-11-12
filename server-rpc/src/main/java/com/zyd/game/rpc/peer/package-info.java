/**
 * <b>服务器间互调的通用模式</b>：一次「有名字的操作」+ 上下文 + 负载，对端按操作名分发给处理器。
 *
 * <p><b>方向无关</b>：mainserver → 跨服、跨服 → mainserver、GM → mainserver 都用这一份。
 * 所以这里<b>不含任何业务字段</b>（没有战区、没有版本、没有服号）—— 那些放进
 * {@link com.zyd.game.rpc.peer.PeerCall#context()}，由对端自己解释。
 *
 * <p><b>为什么放在 {@code server-rpc} 而不是 {@code rpc-core}</b>：{@code rpc-core} 是传输底座
 * （通道、方法描述符、起服务），刻意保持「零业务消息」；而「互调协议面」正是本模块的定位。
 *
 * <p><b>分工（改这块前必读）</b>：
 * <ul>
 *   <li>本包只管<b>信封与分发</b>：操作名 → 处理器；结论只有 OK / REJECTED / UNSUPPORTED /
 *       INVALID_ARGUMENT / FAILED；</li>
 *   <li><b>路由规则不在这里</b>：跨服的路由（按战区、将来可能按别的规则）在
 *       {@code com.zyd.game.rpc.crossserver} 里，通过 {@code CrossServerRouter} 插件化；</li>
 *   <li>「没拿到结论」（传输故障）与「拿到了结论」（上面五种）分开：前者抛
 *       {@code StatusRuntimeException}，后者走返回值。</li>
 * </ul>
 *
 * <p><b>并发</b>：服务端与客户端都无状态（处理器表不可变）；处理器自身必须线程安全。
 */
package com.zyd.game.rpc.peer;
