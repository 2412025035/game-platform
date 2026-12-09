package com.zyd.game.gm.configtable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.zyd.game.misc.configsnapshot.ConfigSnapshot;
import com.zyd.game.misc.configsnapshot.ConfigSnapshotStore;

/**
 * <b>「切换生效并通知」</b>：先切库、再逐台通知；找不到快照要拒绝；单台失败不能掩盖其余台。
 *
 * <p>这三条对应三类真实事故：
 * <ul>
 *   <li>只切库不通知 —— 库里是新版本，线上还是旧的；</li>
 *   <li>快照不存在也回成功 —— 运维以为发了版；</li>
 *   <li>一台失败就整体失败 —— 已切好的服被当成没切，重试会把它们再换一遍。</li>
 * </ul>
 */
public class GmConfigTableApplyServiceTest {

    private static final String ID = "a".repeat(64);

    @Test
    public void activatesThenNotifiesEveryPeer() throws IOException {
        FakeStore store = new FakeStore(ID);
        GmConfigTableService tables = tables(store);
        List<Map<String, String>> calls = new ArrayList<>();
        GmConfigTableApplyService service = new GmConfigTableApplyService(
                tables, (peer, context) -> {
                    calls.add(context);
                    return "snapshot=" + ID.substring(0, 12);
                }, List.of("10.0.0.1:9000", "10.0.0.2:9000"), "tk");

        GmConfigTableApplyService.ApplyResult result = service.apply(ID);

        assertTrue(store.activated, "必须先切库");
        assertEquals(2, result.peers().size());
        assertEquals(2, result.okCount());
        assertEquals(0, result.failedCount());
        assertEquals(2, calls.size());
        for (Map<String, String> context : calls) {
            assertEquals(ID, context.get("tablesSnapshotId"));
            assertEquals("tk", context.get("token"));
            assertTrue(context.get("requestId").startsWith("apply:" + ID));
        }
    }

    @Test
    public void rejectsUnknownSnapshot() throws IOException {
        GmConfigTableService tables = tables(new FakeStore());
        GmConfigTableApplyService service = new GmConfigTableApplyService(
                tables, (peer, context) -> "ok", List.of("10.0.0.1:9000"), "");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.apply(ID));
        assertTrue(e.getMessage().contains("没有快照"), e.getMessage());
    }

    @Test
    public void onePeerFailureDoesNotHideOthers() throws IOException {
        FakeStore store = new FakeStore(ID);
        GmConfigTableService tables = tables(store);
        GmConfigTableApplyService service = new GmConfigTableApplyService(
                tables, (peer, context) -> {
                    if (peer.startsWith("10.0.0.2")) {
                        throw new IllegalStateException("连不上");
                    }
                    return "snapshot=" + ID.substring(0, 12);
                }, List.of("10.0.0.1:9000", "10.0.0.2:9000"), "");

        GmConfigTableApplyService.ApplyResult result = service.apply(ID);

        assertEquals(1, result.okCount());
        assertEquals(1, result.failedCount());
        assertTrue(result.peers().stream().anyMatch(p -> !p.ok() && p.detail().contains("连不上")));
        assertTrue(result.peers().stream().anyMatch(p -> p.ok() && p.detail().contains("snapshot=")));
    }

    @Test
    public void activateWithoutDatabaseIsRejected() throws IOException {
        Path dir = Files.createTempDirectory("gm-ct-");
        GmConfigTableService tables = new GmConfigTableService(dir.toString(), 1024 * 1024);
        assertEquals(false, tables.databaseEnabled());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> tables.activate(ID));
        assertTrue(e.getMessage().contains("reload_tables"), e.getMessage());
    }

    private static GmConfigTableService tables(ConfigSnapshotStore store) throws IOException {
        return new GmConfigTableService(Files.createTempDirectory("gm-ct-").toString(),
                1024 * 1024, store, "dev");
    }

    /** 只记「有没有切过」的存储（库路径本身由集成环境验证）。 */
    private static final class FakeStore implements ConfigSnapshotStore {

        private final Set<String> ids = new HashSet<>();

        private boolean activated;

        private FakeStore(String... snapshotIds) {
            ids.addAll(List.of(snapshotIds));
        }

        @Override
        public Optional<ConfigSnapshot> active(String env) {
            return Optional.empty();
        }

        @Override
        public Optional<ConfigSnapshot> bySnapshotId(String env, String snapshotId) {
            return ids.contains(snapshotId)
                    ? Optional.of(new ConfigSnapshot(env, snapshotId, new byte[] {1}, 1, "gm", "", 0L, true))
                    : Optional.empty();
        }

        @Override
        public void save(String env, String snapshotId, byte[] content, String operator, String reason,
                         long createdAtMs) {
            ids.add(snapshotId);
        }

        @Override
        public boolean activate(String env, String snapshotId) {
            if (!ids.contains(snapshotId)) {
                return false;
            }
            activated = true;
            return true;
        }
    }
}
