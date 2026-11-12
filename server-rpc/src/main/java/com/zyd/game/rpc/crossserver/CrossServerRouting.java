package com.zyd.game.rpc.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * <b>把「业务处理器」包成「带路由的互调处理器」</b>：先路由、再执行、再把路由元信息回填给调用方。
 *
 * <p><b>为什么要有这一层</b>：业务处理器不应该自己算路由（两处算法一漂移，就会出现
 * 「路由到这里、按另一个组的规则结算」）；而通用互调层（{@code peer} 包）又不该认识路由。
 * 所以路由放在这一层：它对每个操作都做同一件事 ——
 * <ol>
 *   <li>问 {@link CrossServerRouter} 该由哪个分片处理（可能被拒绝）；</li>
 *   <li>把「已算好的路由」交给业务处理器；</li>
 *   <li>把路由回填的元信息（版本 / 组 / 周期）原样带回给调用方。</li>
 * </ol>
 *
 * <p><b>换一种路由规则只需要换一个 {@link CrossServerRouter} 实现</b>：本类与业务处理器都不用改。
 *
 * <p><b>并发</b>：返回的处理器表不可变；每个处理器无状态（转调路由与业务处理器），线程安全。
 */
public final class CrossServerRouting {

    private CrossServerRouting() {
    }

    /**
     * 包装一组业务处理器。
     *
     * @param router   路由规则
     * @param handlers 操作名 → 业务处理器
     * @return 操作名 → 带路由的互调处理器（可直接交给 {@code PeerCallServer}）
     */
    public static Map<String, PeerCallHandler> wrap(CrossServerRouter router,
                                                    Map<String, CrossServerHandler> handlers) {
        Objects.requireNonNull(router, "router");
        Objects.requireNonNull(handlers, "handlers");
        Map<String, PeerCallHandler> wrapped = new LinkedHashMap<>();
        for (Map.Entry<String, CrossServerHandler> entry : handlers.entrySet()) {
            CrossServerHandler business = entry.getValue();
            wrapped.put(entry.getKey(), (PeerCall call) -> {
                CrossServerRouter.Route route = router.route(call);
                byte[] payload = business.handle(
                        new CrossServerHandler.Call(call.operation(), call.context(), call.payload(), route));
                return PeerResult.of(payload, route.context());
            });
        }
        return wrapped;
    }
}
