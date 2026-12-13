package com.zyd.game.misc.warzone.placement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Set;

import org.junit.Test;

import com.zyd.game.misc.node.NodeRegistration;
import com.zyd.game.misc.node.NodeRole;
import com.zyd.game.misc.node.NodeStatus;

/** {@link CrossNodeInfo} → 统一节点读模型的映射。 */
public class PlacementNodeRegistrationsTest {

    @Test
    public void crossNodeShouldMapToCrossRoleWithPeerPort() {
        CrossNodeInfo info = new CrossNodeInfo("cross-1", CrossNodeRole.PRIMARY, CrossNodeStatus.DRAINING,
                Set.of("core", "default"), Set.of("ranking"), 2, "10.0.0.5", 9301, 4L);

        NodeRegistration node = PlacementNodeRegistrations.of(info);

        assertEquals("cross-1", node.nodeId());
        assertEquals(Set.of(NodeRole.CROSS), node.roles());
        assertEquals(NodeStatus.DRAINING, node.status());
        assertEquals("多池取排序后的第一个", "core", node.pool());
        assertEquals("10.0.0.5", node.host());
        assertEquals("跨服没有客户端端口", 0, node.clientPort());
        assertEquals(9301, node.peerPort());
        assertEquals(4L, node.generation());
    }

    @Test
    public void statusShouldMapOneToOne() {
        for (CrossNodeStatus status : CrossNodeStatus.values()) {
            CrossNodeInfo info = new CrossNodeInfo("n", CrossNodeRole.PRIMARY, status, Set.of(), Set.of(),
                    1, "h", 1, 0L);
            NodeStatus mapped = PlacementNodeRegistrations.of(info).status();
            assertTrue(status + " 必须有对应映射", mapped == NodeStatus.valueOf(status.name()));
        }
    }
}
