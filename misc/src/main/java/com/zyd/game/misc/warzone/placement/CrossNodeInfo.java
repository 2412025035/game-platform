package com.zyd.game.misc.warzone.placement;

import java.util.Objects;
import java.util.Set;

/**
 * 一台跨服进程的<b>注册快照</b>：承载计算与寻址都用它，但它<b>不是</b>战区或分片的身份。
 *
 * <p><b>为什么地址与身份分成两层</b>：{@code nodeId} 是分片归属的稳定标识（例如 {@code cross-1}），
 * {@code host} / {@code port} / {@code generation} 是它这一代进程的部署信息。
 * 换机器不改 {@code nodeId}，因此承载方案与摘要都不变，只有节点目录换一份地址。
 *
 * <p><b>{@code generation} 的用途</b>：进程每次重启单调递增，用于让持有旧地址的调用方
 * 识别「这个通道是上一代进程的」。它<b>不进分片摘要</b> —— 否则每次重启都会让
 * 「分片方案」看起来变了。
 *
 * <p><b>{@code nodePools} 与 {@code enabledPurposes} 必须同时满足</b>：
 * 池决定「这台是否属于这个活动的机器组」，能力决定「这台装了这个玩法的代码」。
 * 只看池会把分片派给一个没启用该玩法的进程，而它只能拒绝请求。
 *
 * @param nodeId          稳定标识（非空，全局唯一）
 * @param role            {@link CrossNodeRole}
 * @param status          {@link CrossNodeStatus}
 * @param nodePools       所属资源池（例如 {@code default} / {@code core}）；可为空集合
 * @param enabledPurposes 已启用的玩法用途集合
 * @param weight          自动均衡权重，必须为正
 * @param host            对外 gRPC 地址
 * @param port            对外 gRPC 端口
 * @param generation      进程代次（每次重启递增，必须非负）
 */
public record CrossNodeInfo(String nodeId, CrossNodeRole role, CrossNodeStatus status,
                            Set<String> nodePools, Set<String> enabledPurposes, int weight,
                            String host, int port, long generation) {

    public CrossNodeInfo {
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(nodePools, "nodePools");
        Objects.requireNonNull(enabledPurposes, "enabledPurposes");
        Objects.requireNonNull(host, "host");
        if (nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId 不能为空");
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("host 不能为空（nodeId=" + nodeId + "）");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port 越界（1..65535）：" + port + "（nodeId=" + nodeId + "）");
        }
        if (weight <= 0) {
            throw new IllegalArgumentException("weight 必须为正：" + weight + "（nodeId=" + nodeId
                    + "）；备节点也给 1，不要用 0 表示「不参与」—— 那会让权重计算出现除零语义");
        }
        if (generation < 0) {
            throw new IllegalArgumentException("generation 不能为负：" + generation + "（nodeId=" + nodeId + "）");
        }
        nodePools = Set.copyOf(nodePools);
        enabledPurposes = Set.copyOf(enabledPurposes);
    }

    /** 是否声明了某个资源池。 */
    public boolean inPool(String pool) {
        return nodePools.contains(pool);
    }

    /** 是否启用了某个玩法用途。 */
    public boolean supports(String purpose) {
        return enabledPurposes.contains(purpose);
    }
}
