package com.zyd.game.misc.warzone.placement;

import java.util.Set;

import com.zyd.game.misc.node.NodeRegistration;
import com.zyd.game.misc.node.NodeRole;
import com.zyd.game.misc.node.NodeStatus;

/**
 * 把跨服节点注册快照 {@link CrossNodeInfo} 转成统一的节点读模型。
 *
 * <p><b>为什么放在本包而不是 {@code misc.node}</b>:转换要认识 {@link CrossNodeInfo},
 * 而 {@code misc.node} 刻意只依赖 {@code java.base}(它要给游戏服、GM、登录共用)。
 * 让统一模型反过来依赖承载分片的类型,会把「公共形状」变成「跨服专用形状」。
 *
 * <p><b>映射</b>:角色统一为 {@link NodeRole#CROSS}(PRIMARY / STANDBY 是承载角色,
 * 不是进程角色);状态一一对应;{@code port} 是互调 gRPC 端口,所以 {@code clientPort = 0};
 * 池取注册里的第一个(节点目录按池过滤时只需一个代表,多池节点本就不该出现)。
 */
public final class PlacementNodeRegistrations {

    private PlacementNodeRegistrations() {
    }

    public static NodeRegistration of(CrossNodeInfo node) {
        return new NodeRegistration(node.nodeId(), Set.of(NodeRole.CROSS), statusOf(node.status()),
                node.nodePools().stream().sorted().findFirst().orElse(""),
                node.host(), 0, node.port(), node.generation());
    }

    private static NodeStatus statusOf(CrossNodeStatus status) {
        return switch (status) {
            case UP -> NodeStatus.UP;
            case DRAINING -> NodeStatus.DRAINING;
            case DOWN -> NodeStatus.DOWN;
        };
    }
}
