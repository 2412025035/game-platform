package com.zyd.game.misc.node;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Set;

import org.junit.Test;

/** 从 {@code host:port} 列拼节点时的解析与失败口径。 */
public class NodeRegistrationsTest {

    @Test
    public void peerAddressShouldWinForHostAndFillBothPorts() {
        NodeRegistration node = NodeRegistrations.ofHostPorts("1", Set.of(NodeRole.GAME), "default",
                "10.0.0.1:60201", "10.0.0.1:60211", 0L);

        assertEquals("10.0.0.1", node.host());
        assertEquals(60201, node.clientPort());
        assertEquals(60211, node.peerPort());
        assertEquals("10.0.0.1:60201", node.clientHostPort());
        assertEquals("10.0.0.1:60211", node.peerHostPort());
    }

    @Test
    public void missingPeerAddressShouldFallBackToClientHostWithNoPeerPort() {
        NodeRegistration node = NodeRegistrations.ofHostPorts("1", Set.of(NodeRole.GAME), "",
                "10.0.0.1:60201", "", 0L);

        assertEquals("10.0.0.1", node.host());
        assertEquals(60201, node.clientPort());
        assertEquals(0, node.peerPort());
        assertEquals("没有互调端口时是空串，不是 host:0", "", node.peerHostPort());
    }

    @Test
    public void bothAddressesEmptyShouldFail() {
        try {
            NodeRegistrations.ofHostPorts("7", Set.of(NodeRole.GM), "", " ", null, 0L);
            org.junit.Assert.fail("两个地址都空 → 目录里只有一行没有意义的 id，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("7"));
        }
    }

    @Test
    public void malformedAddressShouldNameNodeAndField() {
        try {
            NodeRegistrations.ofHostPorts("3", Set.of(NodeRole.CROSS), "core", "", "10.0.0.1", 0L);
            org.junit.Assert.fail("缺端口必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("3") && expected.getMessage().contains("peerHostPort"));
        }
    }
}
