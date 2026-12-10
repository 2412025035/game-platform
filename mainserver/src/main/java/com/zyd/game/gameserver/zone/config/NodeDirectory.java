package com.zyd.game.gameserver.zone.config;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * <b>节点目录</b>：{@code nodeId → 对外地址}（资源库 {@code nodeconfig} 表）。
 *
 * <h2>为什么需要一张表而不是复用 {@code HostPort4MainServer}</h2>
 * 归属判断改成 {@code ZoneResource.NodeId} 之后，{@code nodeId} 只是一个整数，
 * 而「这个节点对外的 TCP 端口 / 互调端口是什么」仍然必须能查到 —— 否则登录返回给客户端、
 * 跨进程投递都拿不到地址。把地址放进节点目录有两个好处：
 * <ul>
 *   <li><b>一个节点一行</b>：换机器只改一行，不用逐区服改；</li>
 *   <li><b>地址与归属解耦</b>：区服归属是运营数据（哪个单元归哪个节点），地址是部署数据。</li>
 * </ul>
 *
 * <p><b>不可变</b>：随拓扑快照整份替换（热更后换新对象）。
 *
 * <p><b>并发</b>：构造后只读，可被任意线程共享。
 */
public final class NodeDirectory {

    private static final NodeDirectory EMPTY = new NodeDirectory(Collections.<Integer, Node>emptyMap());

    private final Map<Integer, Node> nodesById;

    private NodeDirectory(Map<Integer, Node> nodesById) {
        this.nodesById = nodesById;
    }

    /** 空目录（单测 / 未配置节点时使用）。 */
    public static NodeDirectory empty() {
        return EMPTY;
    }

    /**
     * @param nodesById 节点 id → 节点；{@code null} 视为空
     * @throws IllegalArgumentException 节点 id 非正、地址为空
     */
    public static NodeDirectory of(Map<Integer, Node> nodesById) {
        if (nodesById == null || nodesById.isEmpty()) {
            return EMPTY;
        }
        Map<Integer, Node> copy = new LinkedHashMap<Integer, Node>(nodesById.size());
        for (Map.Entry<Integer, Node> entry : nodesById.entrySet()) {
            Node node = Objects.requireNonNull(entry.getValue(), "节点不能为 null：nodeId=" + entry.getKey());
            if (node.nodeId() != entry.getKey().intValue()) {
                throw new IllegalArgumentException("<NodeDirectory> 键与节点的 id 不一致：key="
                        + entry.getKey() + " node=" + node);
            }
            copy.put(entry.getKey(), node);
        }
        return new NodeDirectory(Collections.unmodifiableMap(copy));
    }

    /** 该节点；没登记返回 {@code null}。 */
    public Node node(int nodeId) {
        return nodesById.get(Integer.valueOf(nodeId));
    }

    /** 该节点对外的 TCP 地址（{@code host:port}）。 */
    public Optional<String> tcpHostPortOf(int nodeId) {
        Node node = node(nodeId);
        return node == null ? Optional.<String>empty() : Optional.of(node.tcpHostPort());
    }

    /** 该节点接收跨进程互调的地址（{@code host:port}）。 */
    public Optional<String> peerHostPortOf(int nodeId) {
        Node node = node(nodeId);
        return node == null ? Optional.<String>empty() : Optional.of(node.peerHostPort());
    }

    public Set<Integer> nodeIds() {
        return nodesById.keySet();
    }

    public int size() {
        return nodesById.size();
    }

    @Override
    public String toString() {
        return "NodeDirectory[nodes=" + nodesById.values() + ']';
    }

    /**
     * 一个节点的对外地址。
     *
     * <p><b>为什么 tcp 与 peer 分开</b>：前者是客户端连的端口，后者是进程间互调（GM / 跨服）的端口。
     * 两者混用会把客户端流量引到互调端点（协议不同，表现是握手失败）。
     */
    public static final class Node {

        private final int nodeId;

        private final String tcpHostPort;

        private final String peerHostPort;

        public Node(int nodeId, String tcpHostPort, String peerHostPort) {
            if (nodeId <= 0) {
                throw new IllegalArgumentException("<NodeDirectory.Node> nodeId 必须为正：" + nodeId);
            }
            this.nodeId = nodeId;
            this.tcpHostPort = requireHostPort(tcpHostPort, "tcpHostPort", nodeId);
            this.peerHostPort = requireHostPort(peerHostPort, "peerHostPort", nodeId);
        }

        private static String requireHostPort(String value, String field, int nodeId) {
            if (value == null || value.isBlank() || value.indexOf(':') < 0) {
                throw new IllegalArgumentException("<NodeDirectory.Node> " + field
                        + " 必须是 host:port：nodeId=" + nodeId + " value=" + value);
            }
            return value.trim();
        }

        public int nodeId() {
            return nodeId;
        }

        public String tcpHostPort() {
            return tcpHostPort;
        }

        public String peerHostPort() {
            return peerHostPort;
        }

        @Override
        public String toString() {
            return "Node[" + nodeId + " tcp=" + tcpHostPort + " peer=" + peerHostPort + ']';
        }
    }
}
