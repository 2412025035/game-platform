package com.zyd.game.gameserver.peer;

import java.util.List;

/**
 * <b>按用户投递的路由策略</b>：回答「这个用户可能在哪几个进程」。
 *
 * <p><b>为什么是策略接口</b>：规则会变（现在按配置的对端清单逐个问；将来可能按
 * {@code userId → zone → 战区 → 服} 推导）。把规则写死在投递器里，每加一种规则都要改投递代码；
 * 抽出来之后换规则只是换一个实现。
 *
 * <p><b>返回值是「候选」而不是「唯一目标」</b>：按用户投递天然不知道人在哪 ——
 * 让调用方依次询问、第一个回「踢到了」的就是目标。这样不需要维护第二套「用户位置」状态
 * （那正是旧 userjob 的机器位置表，已被删除）。
 *
 * <p><b>空列表 = 只问本地</b>（单服部署的常态）。<b>不要返回 {@code null}</b>：
 * 那会让「没配对端」与「路由实现写错」混在一起。
 *
 * <p><b>解析不出来要抛 {@link NoRouteException}</b>，不要返回空列表：空列表的含义是
 * 「只问本地」—— 把「路由表漏了这个区」折成它能静默通过，症状是 GM 报
 * {@code USER_OFFLINE}（人明明在线，只是配置没写）。
 *
 * <p><b>并发</b>：实现会被 GM 线程并发调用，必须线程安全。
 */
public interface UserCallRouter {

    /**
     * 候选对端（按询问顺序；去重由实现保证）。
     *
     * @param userId 目标用户
     * @return 对端 {@code host:port} 列表；空 = 只问本地
     * @throws NoRouteException 知道用户在哪但没有对应服，或完全不知道位置且没有候选
     */
    List<String> candidates(long userId);

    /**
     * <b>路由解析失败</b>：与「用户不在线」是两件事，必须分开报。
     *
     * <p>典型两种：{@code NO_ROUTE}（知道用户属于哪个单元，但 {@code ZoneResource.NodeId} 没回填、
     * 或 {@code nodeconfig} 里没有那个节点）、{@code UNKNOWN_LOCATION}（连所属单元都查不到，
     * 且没有候选清单）。两者的处置都是<b>补库 / 补配置</b>，而不是重发命令 ——
     * 重发只会得到同一个结论。
     */
    final class NoRouteException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String reason;

        public NoRouteException(String reason, String message) {
            super(message);
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("路由失败必须带原因码：调用方据此决定是改配置还是重发");
            }
            this.reason = reason;
        }

        /** 机器可读原因码（{@code NO_ROUTE} / {@code UNKNOWN_LOCATION}）。 */
        public String reason() {
            return reason;
        }
    }
}
