package com.zyd.game.misc.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 节点目录的<b>不可变快照</b>:所有角色共用同一种读模型,按 role / pool 过滤。
 *
 * <p><b>为什么不带版本号</b>:节点表只有个位数到几十行,比较两份快照用 {@code equals}
 * (record + 不可变列表)就够;加版本号会引入「版本号相同但内容不同」的维护负担
 * (与 {@code warzone.placement.NodeDirectory} 同一判断)。
 *
 * <p><b>为什么有 {@link #crossCheck}</b>:静态配置(资源库 {@code nodeconfig})与运行期注册
 * (跨服节点表)是两份来源。地址不一致时,现象是「能查到节点但连不上」。
 * 这个方法把「两份来源对不上」变成一条可断言的结论,由组合根在启动时响亮失败,
 * 而不是等到某次跨服调用超时才发现。
 *
 * @param nodes 全部节点,按 nodeId 升序、不可变
 */
public record NodeRegistrySnapshot(List<NodeRegistration> nodes) {

    public NodeRegistrySnapshot {
        Objects.requireNonNull(nodes, "nodes");
        List<NodeRegistration> sorted = new ArrayList<>(nodes);
        sorted.sort((a, b) -> a.nodeId().compareTo(b.nodeId()));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i - 1).nodeId().equals(sorted.get(i).nodeId())) {
                throw new IllegalArgumentException("节点目录里 nodeId 重复:" + sorted.get(i).nodeId());
            }
        }
        nodes = List.copyOf(sorted);
    }

    public static NodeRegistrySnapshot empty() {
        return new NodeRegistrySnapshot(List.of());
    }

    /** 按 id 取节点;不存在返回空(调用方决定是错误还是正常缺省)。 */
    public Optional<NodeRegistration> node(String nodeId) {
        for (NodeRegistration node : nodes) {
            if (node.nodeId().equals(nodeId)) {
                return Optional.of(node);
            }
        }
        return Optional.empty();
    }

    /** 承担某个角色的节点(保持 nodeId 升序)。 */
    public List<NodeRegistration> withRole(NodeRole role) {
        List<NodeRegistration> selected = new ArrayList<>();
        for (NodeRegistration node : nodes) {
            if (node.hasRole(role)) {
                selected.add(node);
            }
        }
        return List.copyOf(selected);
    }

    /** 某个资源池的节点;{@code pool} 为空时拒绝(空池会匹配所有未填池的节点,看起来像「全选了」)。 */
    public List<NodeRegistration> ofPool(String pool) {
        if (pool == null || pool.isBlank()) {
            throw new IllegalArgumentException("pool 不能为空:空池会匹配所有未填池的节点");
        }
        List<NodeRegistration> selected = new ArrayList<>();
        for (NodeRegistration node : nodes) {
            if (pool.trim().equals(node.pool())) {
                selected.add(node);
            }
        }
        return List.copyOf(selected);
    }

    /**
     * 比对「静态配置」与「运行期注册」两份目录,列出同一 nodeId 的地址冲突。
     *
     * <p>比较的字段:{@code host} 总比;端口只在两侧都提供({@code > 0})时才比 ——
     * 静态表可能不写某个端口,那是「未声明」,不是「不一致」。
     *
     * @param staticNodes 权威来源(例如资源库 {@code nodeconfig})
     * @param runtimeNodes 运行期来源(例如跨服节点注册表)
     * @return 冲突清单;空表示一致(或两侧没有共同节点)
     */
    public static List<NodeDirectoryConflict> crossCheck(NodeRegistrySnapshot staticNodes,
                                                         NodeRegistrySnapshot runtimeNodes) {
        List<NodeDirectoryConflict> conflicts = new ArrayList<>();
        for (NodeRegistration runtime : runtimeNodes.nodes()) {
            Optional<NodeRegistration> maybeStatic = staticNodes.node(runtime.nodeId());
            if (maybeStatic.isEmpty()) {
                continue;
            }
            NodeRegistration expected = maybeStatic.get();
            if (!expected.host().equals(runtime.host())) {
                conflicts.add(new NodeDirectoryConflict(runtime.nodeId(), "host", expected.host(), runtime.host()));
            }
            conflicts.addAll(portConflict(runtime.nodeId(), "peerPort", expected.peerPort(), runtime.peerPort()));
            conflicts.addAll(portConflict(runtime.nodeId(), "clientPort", expected.clientPort(),
                    runtime.clientPort()));
        }
        return List.copyOf(conflicts);
    }

    private static List<NodeDirectoryConflict> portConflict(String nodeId, String field, int expected, int actual) {
        if (expected <= 0 || actual <= 0 || expected == actual) {
            return List.of();
        }
        return List.of(new NodeDirectoryConflict(nodeId, field, Integer.toString(expected),
                Integer.toString(actual)));
    }
}
