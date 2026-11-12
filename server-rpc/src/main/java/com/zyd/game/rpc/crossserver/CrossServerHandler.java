package com.zyd.game.rpc.crossserver;

import java.util.Objects;

/**
 * 跨服业务处理器：一种 {@code operation} 一个实现。
 *
 * <p><b>输入里为什么带 {@link CrossServerRouter.Route}</b>：路由已经由 {@link CrossServerRouter}
 * 算好了（按战区、或按别的规则）。处理器<b>不应该</b>再自己去算一遍 —— 两处算法一漂移，
 * 就会出现「路由到这里、按另一个组的规则结算」。所以把已经算好的结果直接交进来。
 *
 * <p><b>为什么 {@code route.attachment()} 是 {@code Object}</b>：路由规则可插拔，
 * 战区规则附加的是 {@code WarZoneRef}，别的规则附加别的东西。处理器知道自己是哪个领域，
 * 按需强转；拿错类型是编码错误，会在用例/联调时立刻暴露（而不是静默算错）。
 *
 * <p><b>拒绝与失败</b>：业务上「不该处理」用 {@link com.zyd.game.rpc.peer.PeerCallRejectedException}
 * 抛（带原因码）；真正的失败抛其它异常（会被折成 {@code FAILED}）。
 *
 * <p><b>并发</b>：处理器会被不同会话的 lane 并发调用，实现必须线程安全。
 */
@FunctionalInterface
public interface CrossServerHandler {

    /**
     * 执行一次跨服操作。
     *
     * @param call 操作名 + 已算好的路由 + 负载
     * @return 返回负载；没有返回值时返回空数组（不要返回 {@code null}）
     * @throws Exception 任何失败都会被折成 {@code FAILED}，消息里带类型与原因
     */
    byte[] handle(Call call) throws Exception;

    /**
     * 一次调用的上下文。
     *
     * @param operation      操作名（与注册时一致）
     * @param requestContext 调用方给的上下文（路由键、用途、服号……原样带进来，处理器按需读）
     * @param payload        请求负载（可能是空数组，不会是 {@code null}）
     * @param route          路由结果（分片号 + 回填元信息 + 领域附加对象）
     */
    record Call(String operation, java.util.Map<String, String> requestContext, byte[] payload,
                CrossServerRouter.Route route) {

        public Call {
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(route, "route");
            requestContext = requestContext == null ? java.util.Map.of() : java.util.Map.copyOf(requestContext);
            payload = payload == null ? new byte[0] : payload;
        }

        /** 路由到的分片号（战区规则里是战区组号）。 */
        public int shardId() {
            return route.shardId();
        }
    }
}
