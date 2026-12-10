package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

/**
 * {@link NodeDirectory} 的口径（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 归属改成 {@code ZoneResource.NodeId} 之后，nodeId 只是一个整数 —— 客户端要连的
 * {@code host:port} 全从这里查。两类错误都不会抛异常：
 * <ul>
 *   <li><b>tcp 与 peer 混用</b>：把客户端引到互调端点（协议不同，握手失败）；</li>
 *   <li><b>键与节点的 id 不一致</b>：查 1 号节点拿到 2 号的地址，登录进错进程。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link NodeDirectory#of} 里的「键与节点的 id 一致」校验删掉 →
 * {@link #keyMustMatchNodeId()} 红（此时 {@code of({1: Node(2,...)})} 会静默接受）。
 */
public class NodeDirectoryTest {

    @Test
    public void resolvesTcpAndPeerSeparately() {
        NodeDirectory directory = NodeDirectory.of(map(node(1, "10.0.0.1:9000", "10.0.0.1:9001")));

        assertEquals(Optional.of("10.0.0.1:9000"), directory.tcpHostPortOf(1));
        assertEquals(Optional.of("10.0.0.1:9001"), directory.peerHostPortOf(1));
        assertEquals(1, directory.size());
        assertTrue(directory.nodeIds().contains(Integer.valueOf(1)));
    }

    @Test
    public void unknownNodeYieldsEmptyInsteadOfGuessing() {
        NodeDirectory directory = NodeDirectory.of(map(node(1, "10.0.0.1:9000", "10.0.0.1:9001")));

        assertNull(directory.node(2));
        assertFalse("查不到节点必须返回空，不能回落到别的节点", directory.tcpHostPortOf(2).isPresent());
        assertFalse(directory.peerHostPortOf(2).isPresent());
    }

    @Test
    public void emptyDirectoryIsEmpty() {
        assertTrue(NodeDirectory.empty().tcpHostPortOf(1).isEmpty());
        assertEquals(0, NodeDirectory.empty().size());
        assertEquals(0, NodeDirectory.of(null).size());
        assertEquals(0, NodeDirectory.of(Collections.<Integer, NodeDirectory.Node>emptyMap()).size());
    }

    @Test
    public void keyMustMatchNodeId() {
        try {
            NodeDirectory.of(Collections.singletonMap(Integer.valueOf(1),
                    node(2, "10.0.0.1:9000", "10.0.0.1:9001")));
            fail("键 1 对应 nodeId=2 必须抛：否则查 1 号节点会拿到 2 号的地址");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要带两个 id：" + expected.getMessage(),
                    expected.getMessage().contains("1") && expected.getMessage().contains("2"));
        }
    }

    @Test
    public void invalidAddressesAreRejected() {
        assertRejected(0, "10.0.0.1:9000", "10.0.0.1:9001", "nodeId 非正");
        assertRejected(1, null, "10.0.0.1:9001", "tcp 为空");
        assertRejected(1, "10.0.0.1", "10.0.0.1:9001", "tcp 不是 host:port");
        assertRejected(1, "10.0.0.1:9000", " ", "peer 为空");
    }

    private static void assertRejected(int nodeId, String tcp, String peer, String why) {
        try {
            new NodeDirectory.Node(nodeId, tcp, peer);
            fail("应当拒绝：" + why);
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要能定位：" + expected.getMessage(),
                    expected.getMessage().contains("NodeDirectory"));
        }
    }

    private static NodeDirectory.Node node(int nodeId, String tcp, String peer) {
        return new NodeDirectory.Node(nodeId, tcp, peer);
    }

    private static Map<Integer, NodeDirectory.Node> map(NodeDirectory.Node node) {
        return Collections.singletonMap(Integer.valueOf(node.nodeId()), node);
    }
}
