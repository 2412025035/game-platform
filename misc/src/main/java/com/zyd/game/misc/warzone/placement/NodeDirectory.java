package com.zyd.game.misc.warzone.placement;

import java.util.List;
import java.util.Objects;

/**
 * 跨服节点目录的<b>只读快照</b>：路由与承载计算都吃它。
 *
 * <p><b>为什么是快照</b>：与 {@code ZoneDirectorySnapshot} 同一条理由 ——
 * ① 同一时刻两个进程若各自读实时库可能算出两份不同方案；② 事后无法回答「是按哪份节点表算的」；
 * ③ 查询侧不该为了路由而持有写权限。
 *
 * <p><b>为什么不带版本号</b>：节点表只有个位数到几十行，比较两份快照用
 * {@code equals}（record + 不可变列表）就够；加版本号会引入「版本号相同但内容不同」的维护负担。
 *
 * @param nodes 全部已注册节点，<b>按 nodeId 升序、不可变</b>
 */
public record NodeDirectory(List<CrossNodeInfo> nodes) {

    public NodeDirectory {
        Objects.requireNonNull(nodes, "nodes");
        List<CrossNodeInfo> sorted = new java.util.ArrayList<>(nodes);
        sorted.sort((a, b) -> a.nodeId().compareTo(b.nodeId()));
        nodes = List.copyOf(sorted);
    }

    /** 空目录（一个节点都没注册）：承载计算会报 {@code NO_ELIGIBLE_NODE}，而不是静默算出一份空方案。 */
    public static NodeDirectory empty() {
        return new NodeDirectory(List.of());
    }

    /** 按 id 取节点；不存在返回 {@code null}（承载计算按「未知节点」报错，不在这里抛）。 */
    public CrossNodeInfo node(String nodeId) {
        for (CrossNodeInfo node : nodes) {
            if (node.nodeId().equals(nodeId)) {
                return node;
            }
        }
        return null;
    }

    /** 池内节点（不限角色与状态，供故障接管挑备）。 */
    public List<CrossNodeInfo> ofPool(String pool) {
        List<CrossNodeInfo> selected = new java.util.ArrayList<>();
        for (CrossNodeInfo node : nodes) {
            if (node.inPool(pool)) {
                selected.add(node);
            }
        }
        return List.copyOf(selected);
    }
}
