/**
 * <b>跨服 = 通用互调 + 可插拔路由</b>：mainserver 把「涉及跨服 / 跨进程的用户请求」发到跨服进程，
 * 跨服按<b>固定的战区版本</b>做路由，交给注册的处理器执行，再把结果带回。
 *
 * <p><b>跨服进程的形态</b>（2026-11-05 用户拍板）：<b>类似 mainserver，但不对接游戏用户</b> ——
 * 它没有会话、没有登录，只处理来自 mainserver 的跨服请求。所以这一层里没有 User / Session，
 * 只有「信封 + 路由 + 处理器」。
 *
 * <p><b>分两层</b>（2026-11-09 用户拍板：「跨服调用是一种模式，不是一份写死的协议」）：
 * <ul>
 *   <li>协议与分发在 {@code com.zyd.game.rpc.peer}：信封 = 操作名 + 上下文 + 字节负载，
 *       <b>不含任何业务字段</b>（方向不固定：mainserver → 跨服、跨服 → mainserver、GM → mainserver）；</li>
 *   <li>本包只放跨服语义：{@link com.zyd.game.rpc.crossserver.CrossServerRouter}（规则接口）、
 *       {@link com.zyd.game.rpc.crossserver.WarZoneCrossServerRouter}（按战区）、
 *       {@link com.zyd.game.rpc.crossserver.CrossServerRouting}（把业务处理器包成带路由的互调处理器），
 *       以及带类型的门面 {@link com.zyd.game.rpc.crossserver.CrossServerClient}。</li>
 * </ul>
 *
 * <p><b>为什么负载是 {@code bytes}</b>：跨服要承载的是一组业务操作，每种操作的入参与返回都不同。
 * 逐个写进协议会让每加一个操作就要改协议 + 重生成 {@code .ds}；而两侧总是同版本上线，
 * 没有跨版本兼容的压力。所以协议只固定信封，操作内部结构由处理器自己解析。
 *
 * <p><b>为什么路由要能换</b>：现在最常用的规则是「按战区」，将来可能按渠道 / 战场 / 自定义键。
 * 规则写死在服务里，每加一种就要改协议与分发代码；抽成接口之后，换规则只是换一个实现
 * （{@code CrossServerRoutingTest} 用一条与战区无关的规则跑完整 loopback 来钉住这一点）。
 *
 * <p><b>失败分级（调用方据此决定怎么办）</b>：
 * <ul>
 *   <li>协议层五种结论：{@code OK} / {@code REJECTED} / {@code UNSUPPORTED} /
 *       {@code INVALID_ARGUMENT} / {@code FAILED}；</li>
 *   <li>跨服语义是 {@code REJECTED} 的<b>原因码</b>：{@code VERSION_MISMATCH} / {@code NO_ROUTE} /
 *       {@code INVALID_ARGUMENT}，由 {@link com.zyd.game.rpc.crossserver.CrossServerClient} 映射成
 *       带类型的 {@code Status}；<b>未知原因码一律归 {@code FAILED}</b>（不能当 {@code OK}）；</li>
 *   <li>传输故障（{@code UNAVAILABLE} / {@code DEADLINE_EXCEEDED}）<b>照常抛</b> ——
 *       它是「没拿到结论」，与上面两种「拿到了结论」在重试与告警上完全不同。</li>
 * </ul>
 *
 * <p><b>并发</b>：服务端无状态、客户端线程安全；处理器与路由实现由注册方保证线程安全。
 */
package com.zyd.game.rpc.crossserver;
