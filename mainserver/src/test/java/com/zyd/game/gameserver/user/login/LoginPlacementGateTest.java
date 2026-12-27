package com.zyd.game.gameserver.user.login;

import static org.junit.Assert.assertEquals;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.gameserver.zone.placement.PlacementRuntime;
import com.zyd.game.gameserver.zone.placement.PlacementSnapshot;
import com.zyd.game.gameserver.zone.placement.PlacementSource;
import com.zyd.game.gameserver.zone.placement.PlacementState;
import com.zyd.game.gameserver.zone.placement.UnitPlacement;

/**
 * 登录归属闸的四条口径：<b>ACTIVE 放行、DRAINING 拒绝（可重试）、归属在别处拒绝（改路由）、
 * 没有归属记录放行（P0 静态口径）</b>。
 *
 * <p><b>为什么拒绝也要计数</b>：{@code deniedMigrating} / {@code deniedNotOwner} 是
 * 「归属与登录路由不一致」的唯一精确信号；只打日志会被登录失败日志淹没。
 */
public class LoginPlacementGateTest {

    private static final long T0 = 1_700_000_000_000L;

    private PlacementRuntime runtime;

    @After
    public void tearDown() {
        if (runtime != null) {
            runtime.stop();
            runtime = null;
        }
        PlacementRuntime.uninstall();
    }

    private static UnitPlacement unit(int unitId, int owner, PlacementState state) {
        return new UnitPlacement(unitId, owner, 1L, state, Long.MAX_VALUE);
    }

    private void install(UnitPlacement... units) {
        install(false, units);
    }

    private void install(boolean dynamicMode, UnitPlacement... units) {
        Map<Integer, UnitPlacement> map = new LinkedHashMap<>();
        for (UnitPlacement unit : units) {
            map.put(Integer.valueOf(unit.unitId()), unit);
        }
        AtomicReference<PlacementSnapshot> next =
                new AtomicReference<>(new PlacementSnapshot(1L, T0, "test", dynamicMode, map));
        PlacementSource source = new PlacementSource() {
            @Override
            public PlacementSnapshot load() {
                return next.get();
            }

            @Override
            public String name() {
                return "test";
            }
        };
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();
        PlacementRuntime.uninstall();
        PlacementRuntime.install(runtime);
    }

    @Test
    public void withoutRuntimeEverythingIsAllowed() {
        assertEquals("没有归属快照（例如用例/启动早期）：按接入前行为放行",
                LoginPlacementGate.Decision.ALLOW, LoginPlacementGate.check(70));
    }

    @Test
    public void activeOwnedByLocalIsAllowed() {
        install(unit(70, 1, PlacementState.ACTIVE));

        assertEquals(LoginPlacementGate.Decision.ALLOW, LoginPlacementGate.check(70));
    }

    @Test
    public void drainingIsRejectedAndCounted() {
        install(unit(70, 1, PlacementState.DRAINING));

        assertEquals(LoginPlacementGate.Decision.MIGRATING, LoginPlacementGate.check(70));
        assertEquals(Long.valueOf(1L), runtime.stats().snapshot().get("deniedMigrating"));
    }

    @Test
    public void ownedByAnotherNodeIsRejectedAndCounted() {
        install(unit(70, 2, PlacementState.ACTIVE));

        assertEquals(LoginPlacementGate.Decision.NOT_OWNER, LoginPlacementGate.check(70));
        assertEquals(Long.valueOf(1L), runtime.stats().snapshot().get("deniedNotOwner"));
    }

    @Test
    public void fencedIsNotOwner() {
        install(unit(70, 1, PlacementState.FENCED));

        assertEquals(LoginPlacementGate.Decision.NOT_OWNER, LoginPlacementGate.check(70));
    }

    @Test
    public void missingUnitIsAllowedInStaticMode() {
        install(unit(70, 1, PlacementState.ACTIVE));

        assertEquals("没有该单元的归属记录：P0 静态口径下这是常态，必须放行",
                LoginPlacementGate.Decision.ALLOW, LoginPlacementGate.check(999));
    }

    @Test
    public void missingUnitIsRejectedInDynamicMode() {
        install(true, unit(70, 1, PlacementState.ACTIVE));

        assertEquals("动态模式下没有该单元的归属记录：必须 fail-closed（不能按 UNKNOWN 放行）",
                LoginPlacementGate.Decision.NOT_OWNER, LoginPlacementGate.check(999));
        assertEquals(Long.valueOf(1L), runtime.stats().snapshot().get("deniedNotOwner"));
    }
}
