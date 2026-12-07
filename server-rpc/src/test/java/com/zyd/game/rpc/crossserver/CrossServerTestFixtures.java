package com.zyd.game.rpc.crossserver;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.WarZoneQueryService;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 跨服用例共用的输入：一份「两个服同属一组」的已发布快照 + 只读它的查询服务。
 *
 * <p><b>为什么不用 {@code com.zyd.game.rpc.warzone} 测试树里的测试样例</b>：那是包内可见的
 * （{@code TestWarZoneStore} / {@code WarZoneFixtures}），跨包用不了；为了让它们可见而改可见性，
 * 会让「测试样例的边界」变得随意。这里只造跨服用例真正需要的那一份，代价是 40 行。
 */
final class CrossServerTestFixtures {

    static final long DAY = 86_400_000L;

    static final String PURPOSE = "ranking";

    static final String PERIOD = "2026-11-05";

    private CrossServerTestFixtures() {
    }

    /** 两个服（1、2）同属一个组（组号 0）；生效区间覆盖「现在」并开放终点。 */
    static WarZoneSnapshot snapshot(long now) {
        List<ZoneDefinition> zones = new ArrayList<>();
        List<ZoneResourceDefinition> resources = new ArrayList<>();
        for (int zoneId = 1; zoneId <= 2; zoneId++) {
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, 0L, ZoneStatus.OPEN, zoneId, null));
            resources.add(new ZoneResourceDefinition(zoneId, List.of(zoneId)));
        }
        ZoneDirectorySnapshot directory = new ZoneDirectorySnapshot(1L, 0L, zones, resources);
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                new WarZoneRule.ExplicitList(PURPOSE, PERIOD, 1L, List.of(List.of(1, 2))), directory, now);
        return WarZoneSnapshot.of(plan, 1L, now - DAY, -1L);
    }

    /** 只实现跨服路径用得到的查询：按版本取（钉版本）与按时刻取（诊断）。 */
    static WarZoneQuery query(WarZoneSnapshot snapshot) {
        return new WarZoneQuery() {
            @Override
            public WarZoneSnapshot snapshotFor(String purpose, long atMs) {
                if (!snapshot.purpose().equals(purpose) || !snapshot.effectiveAt(atMs)) {
                    throw new WarZoneNotPublishedException(purpose, atMs);
                }
                return snapshot;
            }

            @Override
            public Optional<WarZoneSnapshot> latestFor(String purpose) {
                return snapshot.purpose().equals(purpose) ? Optional.of(snapshot) : Optional.empty();
            }

            @Override
            public Optional<WarZoneSnapshot> versionFor(String purpose, long snapshotVersion) {
                return snapshot.purpose().equals(purpose) && snapshot.snapshotVersion() == snapshotVersion
                        ? Optional.of(snapshot) : Optional.empty();
            }

            @Override
            public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
                return snapshot.purpose().equals(purpose) ? List.of(snapshot) : List.of();
            }

            @Override
            public long currentRevision(String purpose) {
                return snapshot.purpose().equals(purpose) ? 1L : 0L;
            }

            @Override
            public WarZoneRef warZoneOf(String purpose, long atMs, int zoneId) {
                return snapshotFor(purpose, atMs).warZoneOf(zoneId);
            }
        };
    }

    /** 起一个只读的查询服务（端口 0，系统分配）。 */
    static RpcServer startQueryServer(WarZoneSnapshot snapshot) {
        return RpcServer.start(0, new WarZoneQueryService(query(snapshot)).bind());
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
