package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.zyd.game.gm.GmTestDatabase;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@code gm_item_command} 的真实读写（连 MySQL / MariaDB）。
 *
 * <p><b>为什么必须连真库</b>：这里守的是三条 SQL 的语义 —— 条件 UPDATE 的受影响行数、
 * 主键冲突、以及意图文本在 {@code TEXT} 列上的往返。假库（H2 之类）在
 * 「条件更新返回几行」这件事上给不出生产同款答案。
 *
 * <p><b>开启方式</b>：统一走 {@link GmTestDatabase}（显式属性或 {@code -Preal-db-tests}）。
 * 缺省时整类跳过。
 *
 * <p><b>隔离与清理</b>：写入固定在独立测试库 {@code platform_test_gm_command}（自动按 GM schema 建表），
 * 不触碰 {@code platform_gm}；每个用例结束删除自己写入的命令，删除失败会让测试失败。
 */
class JdbcGmItemCommandStoreTest {

    private static Jdbc jdbc;

    private static JdbcGmItemCommandStore store;

    private final String commandId = "test-" + UUID.randomUUID();

    @BeforeAll
    static void openDatabase() {
        jdbc = GmTestDatabase.open("platform_test_gm_command");
        store = new JdbcGmItemCommandStore(jdbc);
    }

    private static GmItemCommand accepted(String commandId, long userId, long nowMs) {
        return GmItemCommand.accepted(commandId, "alice", userId, "GM_GRANT",
                List.of(new GmItemCommand.Row("currency", 1, 500),
                        new GmItemCommand.Row("prop", 42, 3)), nowMs);
    }

    private void cleanup() {
        jdbc.update("DELETE FROM gm_item_command WHERE CommandId = ?", commandId);
    }

    @Test
    void roundTripsIntentAndState() {
        long now = System.currentTimeMillis();
        GmItemCommand command = accepted(commandId, 7L, now);
        try {
            store.insert(command);

            Optional<GmItemCommand> read = store.find(commandId);

            assertTrue(read.isPresent());
            assertEquals(command, read.get(), "意图文本、摘要与状态必须原样往返");
            assertEquals(List.of(new GmItemCommand.Row("currency", 1, 500),
                    new GmItemCommand.Row("prop", 42, 3)), read.get().items());
        } finally {
            cleanup();
        }
    }

    @Test
    void previewRoundTripsAndCanBeConfirmedOnlyOnceBeforeExpiry() {
        long now = System.currentTimeMillis();
        GmItemCommand preview = GmItemCommand.preview(commandId, "alice", 7L, "GM_GRANT",
                List.of(new GmItemCommand.Row("currency", 1, 500)), "INVENTORY",
                "a".repeat(64), "path=INVENTORY; currency:1 requested=500", "INVENTORY|inst|42|digest",
                now + GmItemCommand.PREVIEW_TTL_MS, now);
        try {
            store.insert(preview);

            assertEquals(preview, store.find(commandId).orElseThrow());
            assertFalse(store.confirmPreview(commandId, "b".repeat(64), now + 1));
            assertFalse(store.confirmPreview(commandId, preview.previewDigest(),
                    preview.previewExpiresAtMs() + 1));
            assertEquals(GmItemCommandStatus.PREVIEW, store.find(commandId).orElseThrow().status());

            assertTrue(store.confirmPreview(commandId, preview.previewDigest(), now + 1));
            assertFalse(store.confirmPreview(commandId, preview.previewDigest(), now + 2));
            GmItemCommand confirmed = store.find(commandId).orElseThrow();
            assertEquals(GmItemCommandStatus.ACCEPTED, confirmed.status());
            assertEquals(now + 1, confirmed.confirmedAtMs());
        } finally {
            cleanup();
        }
    }

    @Test
    void duplicateInsertIsRejected() {
        long now = System.currentTimeMillis();
        try {
            store.insert(accepted(commandId, 7L, now));

            assertThrows(RuntimeException.class, () -> store.insert(accepted(commandId, 7L, now)),
                    "同一个 commandId 被受理两次是调用方缺陷，必须当场暴露");
        } finally {
            cleanup();
        }
    }

    @Test
    void claimWinsOnceAndBumpsAttempts() {
        long now = System.currentTimeMillis();
        try {
            store.insert(accepted(commandId, 7L, now));

            assertTrue(store.claimForDispatch(commandId, now, 60_000L), "第一次领取应当成功");
            assertFalse(store.claimForDispatch(commandId, now, 60_000L),
                    "租约未过期时第二次领取必须失败（否则两个操作员各发一次）");

            GmItemCommand after = store.find(commandId).orElseThrow();
            assertEquals(GmItemCommandStatus.PROCESSING, after.status());
            assertEquals(1, after.attemptCount());
        } finally {
            cleanup();
        }
    }

    @Test
    void expiredLeaseCanBeReclaimed() {
        long now = System.currentTimeMillis();
        try {
            store.insert(accepted(commandId, 7L, now));
            assertTrue(store.claimForDispatch(commandId, now, 60_000L));

            assertTrue(store.claimForDispatch(commandId, now + 60_001L, 60_000L),
                    "租约过期后可以重新领取（上一个执行者可能已经死了）");

            assertEquals(2, store.find(commandId).orElseThrow().attemptCount());
        } finally {
            cleanup();
        }
    }

    @Test
    void unknownIsNotFinalAndCanBeReclaimed() {
        long now = System.currentTimeMillis();
        try {
            store.insert(accepted(commandId, 7L, now));
            store.claimForDispatch(commandId, now, 60_000L);
            store.finish(commandId, GmItemCommandStatus.UNKNOWN, "PEER_UNREACHABLE", "超时", now);

            GmItemCommand unknown = store.find(commandId).orElseThrow();
            assertEquals(GmItemCommandStatus.UNKNOWN, unknown.status());
            assertFalse(unknown.isFinal(), "UNKNOWN 未定案：还要按原身份再查");
            assertTrue(store.claimForDispatch(commandId, now + 1L, 60_000L),
                    "未定案的命令可以被重新领取");
        } finally {
            cleanup();
        }
    }

    @Test
    void finishedCommandIsTerminal() {
        long now = System.currentTimeMillis();
        try {
            store.insert(accepted(commandId, 7L, now));
            store.claimForDispatch(commandId, now, 60_000L);
            store.finish(commandId, GmItemCommandStatus.COMMITTED, "SUCCESS", "", now);

            GmItemCommand committed = store.find(commandId).orElseThrow();
            assertEquals(GmItemCommandStatus.COMMITTED, committed.status());
            assertTrue(committed.isFinal());
            assertFalse(store.claimForDispatch(commandId, now + 60_001L, 60_000L),
                    "终态命令不能再被领取（租约过期也不行）");
        } finally {
            cleanup();
        }
    }

    @Test
    void unfinishedListSeesTheCommandUntilItIsSettled() {
        long now = System.currentTimeMillis();
        try {
            store.insert(accepted(commandId, 7L, now));

            List<GmItemCommand> pending = store.findUnfinished(1000);
            assertTrue(pending.stream().anyMatch(command -> command.commandId().equals(commandId)),
                    "刚受理的命令必须出现在待处理清单里（启动恢复靠它）");

            store.claimForDispatch(commandId, now, 60_000L);
            store.finish(commandId, GmItemCommandStatus.COMMITTED, "SUCCESS", "", now);

            assertFalse(store.findUnfinished(1000).stream()
                            .anyMatch(command -> command.commandId().equals(commandId)),
                    "定案后不再是待处理");
        } finally {
            cleanup();
        }
    }
}
