package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.rpc.core.RpcServer;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * <b>「这个进程不提供发布」在运行期是明确的</b>：服务端只 bind 查询服务时，写调用得到
 * {@code UNIMPLEMENTED}，而不是「被业务规则拒绝」。
 *
 * <p><b>它替代了什么</b>：查询与发布合并成一个模块之后，「唯一写入资格」不再由 classpath 保证
 * （任何引了本模块的进程都能调 {@code publish}）。剩下的保证有三条，这是第一条：
 * <b>服务端只 bind 它该提供的服务</b>。另外两条是存储侧乐观锁/幂等、以及需要时加的 operator 鉴权拦截器。
 *
 * <p><b>为什么这条比「看 pom 里有没有依赖」有用</b>：依赖只说明「代码能调到」，
 * 而这条说明「真的调了会怎样」—— 后者才是部署时能依赖的事实。
 */
public class PublishExposureTest {

    private static final long DEADLINE_MS = 5_000L;

    private TestWarZoneStore store;
    private RpcServer queryOnlyServer;
    private WarZonePublishClient publisher;

    @Before
    public void startQueryOnlyServer() {
        store = new TestWarZoneStore();
        // 只挂查询服务：模拟「游戏服进程」——它读得到，但不提供发布。
        queryOnlyServer = RpcServer.start(0, new WarZoneQueryService(store).bind());
        publisher = WarZonePublishClient.connect("127.0.0.1", queryOnlyServer.port(), DEADLINE_MS);
    }

    @After
    public void stopServer() {
        if (publisher != null) {
            publisher.close();
        }
        if (queryOnlyServer != null) {
            queryOnlyServer.close();
        }
    }

    @Test
    public void publishAgainstAQueryOnlyServerShouldBeUnimplemented() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        try {
            publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
            fail("没挂写服务的进程必须拒绝写调用（否则「这个进程不发布」只是文档）");
        } catch (StatusRuntimeException expected) {
            assertEquals("必须是 UNIMPLEMENTED，而不是被业务规则拒绝",
                    Status.Code.UNIMPLEMENTED, expected.getStatus().getCode());
        }
    }

    @Test
    public void publishAgainstAQueryOnlyServerShouldNotWriteAnything() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        try {
            publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
            fail("必须抛 UNIMPLEMENTED");
        } catch (StatusRuntimeException expected) {
            assertEquals(Status.Code.UNIMPLEMENTED, expected.getStatus().getCode());
        }
        assertEquals("被拒的调用不能留下任何写入", 0L, store.currentRevision(WarZoneFixtures.PURPOSE));
    }

    /** 反向事实：本模块确实带写面 —— 否则上面的用例可能只是「类根本没编进去」。 */
    @Test
    public void publishSurfaceShouldExistInThisModule() {
        assertEquals(WarZoneMethods.PUBLISH_SERVICE_NAME + "/PublishWarZone",
                WarZoneMethods.PUBLISH.getFullMethodName());
        // 引用一下两个类型，保证它们真的被编译进本模块（而不是只有名字对）。
        assertNotNull(WarZonePublishClient.class.getName());
        assertNotNull(WarZonePublishService.class.getName());
        assertNotNull(WarZonePublicationService.class.getName());
    }
}