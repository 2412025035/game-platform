package com.zyd.game.misc.node;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.Test;

/**
 * 统一节点目录的不变量与跨来源一致性检查。
 *
 * <p>重点是 {@link NodeRegistrySnapshot#crossCheck}:它把「静态表与运行期注册对不上」
 * 变成一条可断言的结论,而不是散落在两侧日志里的「连不上」。
 */
public class NodeRegistrySnapshotTest {

    private static NodeRegistration game(int nodeId, String host, int peerPort) {
        return new NodeRegistration(Integer.toString(nodeId), Set.of(NodeRole.GAME), NodeStatus.UP, "default",
                host, 60201, peerPort, 1L);
    }

    private static NodeRegistration cross(String nodeId, String host, int peerPort, long generation) {
        return new NodeRegistration(nodeId, Set.of(NodeRole.CROSS), NodeStatus.UP, "core",
                host, 0, peerPort, generation);
    }

    @Test
    public void nodesShouldBeSortedAndDuplicateIdsRejected() {
        NodeRegistrySnapshot snapshot = new NodeRegistrySnapshot(List.of(cross("cross-2", "h", 9002, 1L),
                cross("cross-1", "h", 9001, 1L)));
        assertEquals("cross-1", snapshot.nodes().get(0).nodeId());

        try {
            new NodeRegistrySnapshot(List.of(cross("cross-1", "h", 9001, 1L), cross("cross-1", "h", 9001, 2L)));
            org.junit.Assert.fail("同一 nodeId 两行必须拒绝：否则按 id 查返回哪个是未定义的");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("cross-1"));
        }
    }

    @Test
    public void roleFilterShouldSelectOnlyMatchingNodes() {
        NodeRegistrySnapshot snapshot = new NodeRegistrySnapshot(List.of(game(1, "h1", 9101),
                cross("cross-1", "h2", 9201, 1L), cross("cross-2", "h3", 9202, 1L)));

        assertEquals(1, snapshot.withRole(NodeRole.GAME).size());
        assertEquals(2, snapshot.withRole(NodeRole.CROSS).size());
        assertTrue("没有的角色返回空列表，不是 null", snapshot.withRole(NodeRole.LOGIN).isEmpty());
    }

    @Test
    public void poolFilterShouldRejectBlankPool() {
        NodeRegistrySnapshot snapshot = new NodeRegistrySnapshot(List.of(game(1, "h1", 9101)));
        try {
            snapshot.ofPool(" ");
            org.junit.Assert.fail("空池会匹配所有未填池的节点，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("pool"));
        }
    }

    @Test
    public void registrationShouldDeriveHostPortOnlyWhenPortPresent() {
        assertEquals("h:9101", game(1, "h", 9101).peerHostPort());
        assertEquals("没有互调端口时是空串，不是 h:0", "", cross("c", "h", 0, 1L).peerHostPort());
        assertEquals("客户端端口同理", "", cross("c", "h", 9000, 1L).clientHostPort());
    }

    @Test
    public void crossCheckShouldReportAddressMismatch() {
        NodeRegistrySnapshot statics = new NodeRegistrySnapshot(List.of(game(1, "10.0.0.1", 9101)));
        NodeRegistrySnapshot runtime = new NodeRegistrySnapshot(List.of(game(1, "10.0.0.2", 9101)));

        List<NodeDirectoryConflict> conflicts = NodeRegistrySnapshot.crossCheck(statics, runtime);
        assertEquals(1, conflicts.size());
        assertEquals("host", conflicts.get(0).field());
        assertEquals("10.0.0.1", conflicts.get(0).expected());
        assertEquals("10.0.0.2", conflicts.get(0).actual());
    }

    @Test
    public void crossCheckShouldIgnorePortsNotDeclaredOnOneSide() {
        // 静态表只写了 peer 端口，运行期只登记了另一个端口：未声明 ≠ 不一致。
        NodeRegistrySnapshot statics = new NodeRegistrySnapshot(List.of(
                new NodeRegistration("1", Set.of(NodeRole.GAME), NodeStatus.UP, "default", "h", 0, 9101, 1L)));
        NodeRegistrySnapshot runtime = new NodeRegistrySnapshot(List.of(
                new NodeRegistration("1", Set.of(NodeRole.GAME), NodeStatus.UP, "default", "h", 60201, 0, 2L)));

        assertTrue("只比两侧都提供的端口", NodeRegistrySnapshot.crossCheck(statics, runtime).isEmpty());
    }

    @Test
    public void crossCheckShouldSkipNodesMissingOnEitherSide() {
        NodeRegistrySnapshot statics = new NodeRegistrySnapshot(List.of(game(1, "h1", 9101)));
        NodeRegistrySnapshot runtime = new NodeRegistrySnapshot(List.of(cross("cross-1", "h2", 9201, 1L)));

        assertFalse("没有共同节点时没有冲突，也不是「全部不匹配」",
                !NodeRegistrySnapshot.crossCheck(statics, runtime).isEmpty());
    }
}
