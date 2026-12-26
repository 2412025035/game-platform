package com.zyd.game.gameserver.peer;

import com.zyd.game.gameserver.zone.NodeIdConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link PeerExtension#mailForwarder} 的装配退化：没配本进程节点 id（{@code localNodeId <= 0}）时
 * 不装配跨节点转发（{@code null} = 只做本地投递，单服 / 滚动升级期间保持旧行为）；配了则装配真实转发器。
 *
 * <p>为什么用双参重载：测试类路径自带 {@code mainserver-config/msConfig.xml}（{@code NodeId=1}），
 * 单参重载（读 {@link NodeIdConfig}）在单测里恒为非空，只能经 {@code mailForwarder(localNodeId, config)}
 * 直接观测「未配节点 id」分支；单参重载本身另有系统属性覆盖的冒烟断言。
 */
public class PeerExtensionMailForwarderTest {

    private String previousNodeId;

    private static UserCallConfig config() {
        return new UserCallConfig(List.of(), 2_000L, "t");
    }

    @Before
    public void clearNodeId() {
        previousNodeId = System.getProperty(NodeIdConfig.PROPERTY);
        System.clearProperty(NodeIdConfig.PROPERTY);
    }

    @After
    public void restoreNodeId() {
        if (previousNodeId == null) {
            System.clearProperty(NodeIdConfig.PROPERTY);
        } else {
            System.setProperty(NodeIdConfig.PROPERTY, previousNodeId);
        }
    }

    @Test
    public void noNodeIdDisablesForwarding() {
        assertNull("localNodeId<=0（未配节点 id）时转发器必须为 null（退化为只做本地投递）",
                PeerExtension.mailForwarder(0, config()));
        assertNull("负数节点 id 同样视为未配置",
                PeerExtension.mailForwarder(-1, config()));
    }

    @Test
    public void configuredNodeIdBuildsForwarder() {
        PeerMailSendOperation.Forwarder forwarder = PeerExtension.mailForwarder(1, config());

        assertTrue("配了节点 id 应装配跨节点转发器，实际：" + forwarder,
                forwarder instanceof PeerMailSendForwarder);
    }

    @Test
    public void singleArgOverloadHonoursNodeIdConfig() {
        // 系统属性优先于 msConfig.xml：设成 7 后（单测环境下 NodeIdConfig 可读到）单参重载应装配转发器。
        System.setProperty(NodeIdConfig.PROPERTY, "7");

        PeerMailSendOperation.Forwarder forwarder = PeerExtension.mailForwarder(config());

        assertTrue("单参重载应从 NodeIdConfig 读节点 id 并装配转发器，实际：" + forwarder,
                forwarder instanceof PeerMailSendForwarder);
    }
}
