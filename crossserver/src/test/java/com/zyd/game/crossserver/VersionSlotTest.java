package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.actor.ActorKey;

/**
 * 版本槽与运行时：多期共存、状态机单向、回调各司其职。
 */
public class VersionSlotTest {

    /** 记录回调的单元。 */
    static final class FakeUnit implements WarZoneUnit {

        final String name;

        final List<String> calls = new ArrayList<>();

        FakeUnit(String name) {
            this.name = name;
        }

        @Override
        public void onLoad() {
            calls.add("load");
        }

        @Override
        public void onDraining() {
            calls.add("draining");
        }

        @Override
        public void onFlushBeforeHandoff() {
            calls.add("flush");
        }

        @Override
        public void onUnload() {
            calls.add("unload");
        }

        @Override
        public void onFenced() {
            calls.add("fenced");
        }

        @Override
        public byte[] handle(String operation, byte[] payload) {
            return new byte[0];
        }

        @Override
        public ActorKey routeActorKey(ActorKey shardActor, String operation, byte[] payload) {
            return shardActor;
        }
    }

    @Test
    public void stateMachineShouldBeOneWay() {
        VersionSlot slot = new VersionSlot("activity_a", 1L);
        assertEquals(VersionSlot.State.NEW, slot.state());

        slot.activate();
        assertEquals(VersionSlot.State.ACTIVE, slot.state());

        slot.beginDraining();
        assertEquals(VersionSlot.State.DRAINING, slot.state());

        try {
            slot.activate();
            fail("DRAINING 不能回到 ACTIVE：交接中的槽被复活会让两台进程同时认为自己在服务");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("不能回到 ACTIVE"));
        }

        slot.unload();
        assertEquals(VersionSlot.State.UNLOADED, slot.state());
    }

    @Test
    public void callbacksShouldBeAppliedToTheRightPath() {
        VersionSlot slot = new VersionSlot("activity_a", 1L);
        FakeUnit unit = new FakeUnit("u0");
        slot.registerUnit(0, unit);
        slot.activate();

        slot.beginDraining();
        slot.flush();
        slot.unload();
        slot.unload();

        assertEquals(List.of("draining", "flush", "unload"), unit.calls);
    }

    @Test
    public void fenceShouldNotFlush() {
        VersionSlot slot = new VersionSlot("global_core", 7L);
        FakeUnit unit = new FakeUnit("core");
        slot.registerUnit(0, unit);
        slot.activate();

        slot.fence();

        assertEquals("失联自裁不允许刷库（刷了可能覆盖新主的数据）", List.of("fenced"), unit.calls);
        assertEquals(VersionSlot.State.UNLOADED, slot.state());
    }

    @Test
    public void duplicateGroupWithDifferentUnitShouldBeRejected() {
        VersionSlot slot = new VersionSlot("activity_a", 1L);
        slot.registerUnit(0, new FakeUnit("a"));
        try {
            slot.registerUnit(0, new FakeUnit("b"));
            fail("同一组只能有一套状态");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("第 0 组"));
        }
    }

    @Test
    public void activateNewVersionShouldDrainTheOldOne() {
        FeatureRuntime runtime = new FeatureRuntime("activity_a", FeatureLifecycleType.PERIODIC);
        VersionSlot v1 = runtime.slotFor(1L);
        FakeUnit unitV1 = new FakeUnit("v1");
        v1.registerUnit(0, unitV1);
        runtime.activate(1L);

        VersionSlot v2 = runtime.slotFor(2L);
        v2.registerUnit(0, new FakeUnit("v2"));
        runtime.activate(2L);

        assertEquals(VersionSlot.State.ACTIVE, v2.state());
        assertEquals("旧期必须转收尾：它还要把已开始的结算跑完", VersionSlot.State.DRAINING, v1.state());
        assertTrue(unitV1.calls.contains("draining"));
        assertEquals(java.util.Optional.of(2L), runtime.activeVersion());
        assertTrue("两期必须共存（同一进程里新旧两个槽）", runtime.slots().size() == 2);
    }

    @Test
    public void forgetShouldOnlyDropUnloadedSlots() {
        FeatureRuntime runtime = new FeatureRuntime("activity_a", FeatureLifecycleType.PERIODIC);
        VersionSlot slot = runtime.slotFor(1L);
        slot.registerUnit(0, new FakeUnit("u"));
        slot.activate();

        runtime.forget(1L);
        assertTrue("ACTIVE 的槽不能被忘掉：那等于主动丢状态", runtime.slot(1L).isPresent());

        slot.fence();
        runtime.forget(1L);
        assertFalse(runtime.slot(1L).isPresent());
    }

    @Test
    public void unitShouldBeResolvableByVersionAndGroup() {
        FeatureRuntime runtime = new FeatureRuntime("activity_a", FeatureLifecycleType.PERIODIC);
        VersionSlot slot = runtime.slotFor(3L);
        FakeUnit unit = new FakeUnit("u");
        slot.registerUnit(2, unit);
        runtime.activate(3L);

        assertSame(unit, runtime.unit(3L, 2).orElseThrow());
        assertTrue(runtime.unit(3L, 0).isEmpty());
        assertTrue(runtime.unit(4L, 2).isEmpty());
    }

    @Test
    public void handingOffOneGroupShouldKeepSiblingsAndSlotActive() {
        FeatureRuntime runtime = new FeatureRuntime("activity_a", FeatureLifecycleType.PERIODIC);
        VersionSlot slot = runtime.slotFor(5L);
        FakeUnit moved = new FakeUnit("moved");
        FakeUnit sibling = new FakeUnit("sibling");
        slot.registerUnit(0, moved);
        slot.registerUnit(3, sibling);
        runtime.activate(5L);

        assertTrue("首次进入交接要返回 true", runtime.drainUnit(5L, 0));
        assertTrue("重复 drain 不应再触发 onDraining（交接失败会重试）", !runtime.drainUnit(5L, 0));
        runtime.flushUnit(5L, 0);
        runtime.releaseUnit(5L, 0);

        assertEquals("交接只跑该组的回调", List.of("draining", "flush", "unload"), moved.calls);
        assertEquals("槽状态必须还是 ACTIVE：置 DRAINING 会让同版本所有组被路由拒绝",
                VersionSlot.State.ACTIVE, slot.state());
        assertTrue("被交接的组已移除", slot.unit(0).isEmpty());
        assertSame("同版本其它组必须原样留着", sibling, slot.unit(3).orElseThrow());
        assertEquals(List.of(3), slot.groupIndexes());
        assertFalse("其它组不该被牵连", sibling.calls.contains("draining"));
        assertFalse(slot.isHandingOff(0));
    }

    @Test
    public void releasingTheLastGroupOfADrainingSlotShouldUnloadIt() {
        FeatureRuntime runtime = new FeatureRuntime("activity_a", FeatureLifecycleType.PERIODIC);
        VersionSlot slot = runtime.slotFor(6L);
        slot.registerUnit(0, new FakeUnit("a"));
        slot.registerUnit(1, new FakeUnit("b"));
        runtime.activate(6L);
        // 换期收尾：整槽先进入 DRAINING，然后各组逐个被切走。
        slot.beginDraining();

        runtime.releaseUnit(6L, 0);
        assertEquals("还有组时不许卸载整槽", VersionSlot.State.DRAINING, slot.state());

        runtime.releaseUnit(6L, 1);
        assertEquals("最后一组切走后整槽卸载（槽空才卸载）", VersionSlot.State.UNLOADED, slot.state());
    }

    @Test
    public void redispatchAfterHandoffShouldRegisterAgainAndClearTheMark() {
        VersionSlot slot = new VersionSlot("activity_a", 7L);
        FakeUnit first = new FakeUnit("first");
        slot.registerUnit(2, first);
        slot.activate();

        slot.drainUnit(2);
        slot.releaseUnit(2);
        assertFalse(slot.isHandingOff(2));

        FakeUnit second = new FakeUnit("second");
        slot.registerUnit(2, second);
        assertSame("交接出去又被派回来时要能重新装载", second, slot.unit(2).orElseThrow());
        assertFalse("重新登记后不能再带交接标记", slot.isHandingOff(2));
    }
}
