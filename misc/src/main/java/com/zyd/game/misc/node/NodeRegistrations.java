package com.zyd.game.misc.node;

import java.util.Set;

/**
 * 把各来源的「节点行」转成统一的 {@link NodeRegistration}。
 *
 * <p><b>为什么是通用 {@code host:port} 字符串而不是某个模块的类型</b>:游戏服的节点行来自
 * 资源库 {@code nodeconfig}({@code TcpHostPort} / {@code PeerHostPort} 两列),而 {@code misc}
 * 不认识 {@code mainserver} 的类型。收字符串之后,组合根补一行调用即可,不必把整个目录类型搬过来。
 *
 * <p><b>解析失败一律抛</b>:地址写错的表现是「节点在目录里但连不上」,这种错误必须停在启动期,
 * 不能折成「没有地址」继续跑。
 */
public final class NodeRegistrations {

    private NodeRegistrations() {
    }

    /**
     * 由两列地址拼一个节点。
     *
     * @param nodeId       稳定标识
     * @param roles        承担的角色
     * @param pool         资源池;没有时传空串
     * @param clientHostPort 客户端地址({@code host:port});空串/空白表示不提供
     * @param peerHostPort   互调地址({@code host:port});空串/空白表示不提供
     * @param generation   进程代次;静态配置没有代次时传 {@code 0}
     */
    public static NodeRegistration ofHostPorts(String nodeId, Set<NodeRole> roles, String pool,
                                               String clientHostPort, String peerHostPort, long generation) {
        return new NodeRegistration(nodeId, roles, NodeStatus.UP, pool,
                hostOf(nodeId, peerHostPort, clientHostPort),
                portOf(nodeId, "clientHostPort", clientHostPort),
                portOf(nodeId, "peerHostPort", peerHostPort),
                generation);
    }

    private static String hostOf(String nodeId, String peerHostPort, String clientHostPort) {
        String peer = peerHostPort == null ? "" : peerHostPort.trim();
        if (!peer.isEmpty()) {
            return splitHostPort(nodeId, "peerHostPort", peer)[0];
        }
        String client = clientHostPort == null ? "" : clientHostPort.trim();
        if (!client.isEmpty()) {
            return splitHostPort(nodeId, "clientHostPort", client)[0];
        }
        throw new IllegalArgumentException("节点 " + nodeId + " 两个地址都是空的：至少要有一个 host:port，"
                + "否则它在目录里只是一行没有意义的 id");
    }

    private static int portOf(String nodeId, String field, String hostPort) {
        if (hostPort == null || hostPort.isBlank()) {
            return 0;
        }
        return Integer.parseInt(splitHostPort(nodeId, field, hostPort.trim())[1]);
    }

    /** 拆 {@code host:port};host 允许含 IPv6 的冒号形态由部署方保证,这里只认最后一个冒号。 */
    private static String[] splitHostPort(String nodeId, String field, String value) {
        int colon = value.lastIndexOf(':');
        if (colon <= 0 || colon == value.length() - 1) {
            throw new IllegalArgumentException("节点 " + nodeId + " 的 " + field + " 不是 host:port：" + value);
        }
        String host = value.substring(0, colon).trim();
        String portText = value.substring(colon + 1).trim();
        if (host.isEmpty()) {
            throw new IllegalArgumentException("节点 " + nodeId + " 的 " + field + " 缺 host：" + value);
        }
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("节点 " + nodeId + " 的 " + field + " 端口不是整数：" + value, e);
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("节点 " + nodeId + " 的 " + field + " 端口越界（1..65535）：" + value);
        }
        return new String[] {host, Integer.toString(port)};
    }
}
