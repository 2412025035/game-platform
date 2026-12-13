package com.zyd.game.misc.node;

import java.util.Objects;
import java.util.Set;

/**
 * 一个节点的<b>注册快照</b>:身份 + 角色 + 地址 + 代次。
 *
 * <p><b>身份与地址分层</b>:{@code nodeId} 是稳定标识(换机器不改),
 * {@code host} / {@code ports} / {@code generation} 是这一代进程的部署信息。
 * 归属(区服归哪个节点、战区由哪个节点承载)<b>不在这里</b>。
 *
 * @param nodeId     稳定标识(非空)
 * @param roles      承担的角色(至少一个)
 * @param status     运行状态
 * @param pool       资源池(例如 {@code default} / {@code core});没有时为空串
 * @param host       对外地址
 * @param clientPort 客户端连接端口(游戏服/登录的 TCP 端口);不提供时为 {@code 0}
 * @param peerPort   进程间互调端口(gRPC);不提供时为 {@code 0}
 * @param generation 进程代次(每次重启递增,非负);不进任何摘要
 */
public record NodeRegistration(String nodeId, Set<NodeRole> roles, NodeStatus status, String pool,
                               String host, int clientPort, int peerPort, long generation) {

    public NodeRegistration {
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(roles, "roles");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(pool, "pool");
        Objects.requireNonNull(host, "host");
        if (nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId 不能为空");
        }
        if (roles.isEmpty()) {
            throw new IllegalArgumentException("roles 不能为空:节点至少承担一个角色（nodeId=" + nodeId + "）");
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("host 不能为空（nodeId=" + nodeId + "）");
        }
        if (clientPort < 0 || clientPort > 65535) {
            throw new IllegalArgumentException("clientPort 越界（0..65535，0 = 不提供）：" + clientPort);
        }
        if (peerPort < 0 || peerPort > 65535) {
            throw new IllegalArgumentException("peerPort 越界（0..65535，0 = 不提供）：" + peerPort);
        }
        if (generation < 0) {
            throw new IllegalArgumentException("generation 不能为负：" + generation + "（nodeId=" + nodeId + "）");
        }
        roles = Set.copyOf(roles);
        pool = pool.trim();
    }

    /** 是否承担某个角色。 */
    public boolean hasRole(NodeRole role) {
        return roles.contains(role);
    }

    /** 互调地址 {@code host:peerPort};没有互调端口时返回空串(不是 {@code "host:0"})。 */
    public String peerHostPort() {
        return peerPort == 0 ? "" : host + ":" + peerPort;
    }

    /** 客户端地址 {@code host:clientPort};没有客户端端口时返回空串。 */
    public String clientHostPort() {
        return clientPort == 0 ? "" : host + ":" + clientPort;
    }
}
