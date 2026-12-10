package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * lane 登记表的边界：能加、能查、冻结后不能再加，以及「配置集合 == 登记集合」这条等号。
 *
 * <h2>为什么用一个临时登记表而不是全局表</h2>
 * 全局登记表在配置加载后会被冻结，而 surefire 默认复用 JVM —— 先跑的用例一旦加载过配置，
 * 后面任何 {@code define} 都会抛。用 {@link LaneRegistry} 的私有实例，
 * 用例之间互不污染，也不依赖执行顺序。
 *
 * <h2>这些用例挡的是什么</h2>
 * <ul>
 *   <li>{@link #definingCustomLaneIsAcceptedWhenConfigDeclaresIt()}：下游追加 lane 的主路径
 *       —— 少了它，「允许扩展」只是句空话；</li>
 *   <li>{@link #missingLaneConfigurationNamesTheLane()}：登记了但忘了写配置
 *       —— 运行期表现是该 lane 窗口为 0、消息永久阻塞，比启动失败难查得多；</li>
 *   <li>{@link #unknownLaneInConfigIsRejected()}：配置写了没登记的名字
 *       —— 静默忽略会让「我明明配了 MAIL」与「MAIL 没生效」同时成立；</li>
 *   <li>{@link #defineAfterFreezeFailsWithActionableMessage()}：登记顺序错了
 *       —— 消息必须说明改放哪里，否则只有「已冻结」三个字没法修。</li>
 * </ul>
 */
public class ActorLaneRegistryTest {

    /** 一个完整的最小配置：三个内置 lane 各一段。 */
    private static final String BASE_XML = ""
            + "<ActorRuntimeConfig>"
            + "  <Common readyQueueCapacity=\"1024\"/>"
            + "  <Lane name=\"CRITICAL\" window=\"8\"/>"
            + "  <Lane name=\"NORMAL\" window=\"16\"/>"
            + "  <Lane name=\"BEST_EFFORT\" window=\"8\"/>"
            + "</ActorRuntimeConfig>";

    /** 同上，额外声明一个自定义 lane。 */
    private static final String XML_WITH_MAIL = ""
            + "<ActorRuntimeConfig>"
            + "  <Common readyQueueCapacity=\"1024\"/>"
            + "  <Lane name=\"CRITICAL\" window=\"8\"/>"
            + "  <Lane name=\"NORMAL\" window=\"16\"/>"
            + "  <Lane name=\"BEST_EFFORT\" window=\"8\"/>"
            + "  <Lane name=\"MAIL\" window=\"4\"/>"
            + "</ActorRuntimeConfig>";

    @Test
    public void builtInLanesAreRegisteredOutOfTheBox() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();

        assertTrue("内置三个 lane 必须默认可用，否则任何配置都起不来",
                registry.names().containsAll(java.util.List.of("CRITICAL", "NORMAL", "BEST_EFFORT")));
    }

    @Test
    public void customLaneCarriesItsOwnPolicy() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();

        ActorLane mail = registry.define("MAIL", LanePolicy.critical());

        assertEquals("MAIL", mail.name());
        assertTrue("自定义 lane 必须能表达「拒绝可丢消息」——这正是它相对 NORMAL 的差别",
                mail.rejectsDiscardOnShutdown());
        assertEquals(ActorShutdownDisposition.MUST_CONSUME, mail.defaultShutdownDisposition());
    }

    @Test
    public void redefiningSameLaneIdempotentlyReturnsExistingInstance() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();

        ActorLane first = registry.define("MAIL", LanePolicy.normal());
        ActorLane second = registry.define("MAIL", LanePolicy.normal());

        assertTrue("两个入口类各自登记同一个 lane 是合理场景，不该启动失败", first == second);
        assertEquals(1, registry.registered().stream().filter(l -> l.name().equals("MAIL")).count());
    }

    @Test
    public void conflictingPolicyForSameNameIsRejected() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();
        registry.define("MAIL", LanePolicy.normal());

        try {
            registry.define("MAIL", LanePolicy.bestEffort());
            fail("同一个 lane 的丢弃语义只能有一个定义；两份代码有分歧必须由人裁决");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要带 lane 名：" + expected.getMessage(), expected.getMessage().contains("MAIL"));
        }
    }

    @Test
    public void laneNameMustBeUpperSnakeCase() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();
        for (String bad : new String[] {"mail", "Mail", "MAIL-LANE", "_MAIL", ""}) {
            try {
                registry.define(bad, LanePolicy.normal());
                fail("非法 lane 名必须被拒绝：" + bad);
            } catch (IllegalArgumentException expected) {
                assertTrue("消息要回显原始名字，否则小写笔误会被当成配置问题去查："
                                + expected.getMessage(),
                        bad.isEmpty() || expected.getMessage().contains(bad));
            }
        }
    }

    @Test
    public void laneNameLongerThanSixteenIsRejected() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();

        try {
            registry.define("MAIL_DELIVERY_LONG", LanePolicy.normal());
            fail("超过 16 字符会在写 actor_permit_expansion_log.Profile(VARCHAR(16)) 时才失败，"
                    + "那时扩容已经生效，失败点离原因很远");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要说明 16 这个数从哪来：" + expected.getMessage(),
                    expected.getMessage().contains("16"));
        }
    }

    @Test
    public void contradictoryPolicyIsRejected() {
        try {
            LanePolicy.of(ActorShutdownDisposition.DISCARD_ON_SHUTDOWN, true);
            fail("默认就可丢、却又拒绝可丢消息 —— 这种 lane 提交不了任何可丢消息");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void defineAfterFreezeFailsWithActionableMessage() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();
        registry.freeze();

        try {
            registry.define("MAIL", LanePolicy.normal());
            fail("冻结之后新增 lane 会导致「没有配置、窗口为 0、消息永久阻塞」，必须拒绝");
        } catch (IllegalStateException expected) {
            String message = expected.getMessage();
            assertTrue("消息要点出这个 lane：" + message, message.contains("MAIL"));
            assertTrue("只说「已冻结」没法修，必须指出把 define 移到入口类静态初始化块：" + message,
                    message.contains("静态初始化"));
        }
    }

    @Test
    public void definingCustomLaneIsAcceptedWhenConfigDeclaresIt() throws Exception {
        LaneRegistry registry = LaneRegistry.withBuiltIns();
        registry.define("MAIL", LanePolicy.normal());

        ActorRuntimeConfig config = ActorRuntimeConfigParser.parse(
                stream(XML_WITH_MAIL), registry);

        ActorLane mail = registry.byName("MAIL");
        assertNotNull(mail);
        assertEquals("配置里的窗口要落到这个 lane 上", 4, config.laneConfig(mail).maxConcurrentTasks());
    }

    @Test
    public void missingLaneConfigurationNamesTheLane() throws Exception {
        LaneRegistry registry = LaneRegistry.withBuiltIns();
        registry.define("MAIL", LanePolicy.normal());

        try {
            ActorRuntimeConfigParser.parse(stream(BASE_XML), registry);
            fail("登记了 MAIL 却只配了三个内置 lane，必须失败");
        } catch (IllegalStateException expected) {
            String message = expected.getMessage();
            assertTrue("消息要点名缺的是 MAIL：" + message, message.contains("MAIL"));
            assertTrue("还要给出该补的那一行，否则读者得自己拼 XML：" + message,
                    message.contains("Lane") && message.contains("window"));
        }
    }

    @Test
    public void unknownLaneInConfigIsRejected() throws Exception {
        LaneRegistry registry = LaneRegistry.withBuiltIns();

        try {
            ActorRuntimeConfigParser.parse(stream(XML_WITH_MAIL), registry);
            fail("配置写了 MAIL 但代码没登记，必须失败（绝不能静默忽略这一段）");
        } catch (IllegalStateException expected) {
            String message = expected.getMessage();
            assertTrue("消息要点名 MAIL：" + message, message.contains("MAIL"));
            assertTrue("还要提示需要先在代码里登记：" + message, message.contains("ActorLane.define"));
        }
    }

    @Test
    public void frozenRegistryRejectsLateLane() {
        LaneRegistry registry = LaneRegistry.withBuiltIns();
        assertFalse(registry.isFrozen());

        registry.freeze();

        assertTrue(registry.isFrozen());
    }

    private static ByteArrayInputStream stream(String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }
}
