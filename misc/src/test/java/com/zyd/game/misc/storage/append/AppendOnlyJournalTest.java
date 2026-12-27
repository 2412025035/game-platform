package com.zyd.game.misc.storage.append;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.storage.TableWritePolicy;
import com.zyd.game.misc.storage.WriteMode;
import com.zyd.game.misc.storage.WriteSemantics;
import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * {@link AppendOnlyJournal}：<b>批量、失败保留并优先重试、队列满走 outbox、没有 outbox 时显式失败</b>。
 */
public class AppendOnlyJournalTest {

    private static final String TABLE = "test_journal";

    @Before
    public void setUp() {
        TableWritePolicy.register(TABLE, WriteMode.APPEND_ONLY, WriteSemantics.APPEND, 1_000L, "用例");
    }

    @After
    public void tearDown() {
        TableWritePolicy.resetForTests();
    }

    @Test
    public void batchesInOrder() {
        FakeSink sink = new FakeSink();
        AppendOnlyJournal<Row> journal = new AppendOnlyJournal<>(TABLE, sink, CODEC, 10, 2, null);
        for (int i = 1; i <= 5; i++) {
            journal.append(new Row(i, "r" + i));
        }

        FlushTarget.FlushOutcome outcome = journal.flush();
        assertEquals(5, outcome.written());
        assertEquals(List.of(2, 2, 1), sink.batchSizes);
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), ids(sink.written));
        assertEquals(0, journal.pendingCount());
    }

    @Test
    public void flushWhereWritesOnlyMatchingRowsAndKeepsOthersForNextFlush() {
        FakeSink sink = new FakeSink();
        AppendOnlyJournal<Row> journal = new AppendOnlyJournal<>(TABLE, sink, CODEC, 10, 2, null);
        for (int i = 1; i <= 5; i++) {
            journal.append(new Row(i, "r" + i));
        }

        FlushTarget.FlushOutcome outcome = journal.flushWhere(row -> row.id() % 2 == 0);

        assertEquals("只刷属于目标单元的行", 2, outcome.written());
        assertEquals(List.of(2L, 4L), ids(sink.written));
        assertEquals("不匹配的行留在队列里等下一轮", 3, journal.pendingCount());

        journal.flush();
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L), new HashSet<>(ids(sink.written)));
        assertEquals(0, journal.pendingCount());
    }

    @Test
    public void failureKeepsRowsAndRetriesFirst() {
        FakeSink sink = new FakeSink();
        AppendOnlyJournal<Row> journal = new AppendOnlyJournal<>(TABLE, sink, CODEC, 10, 2, null);
        for (int i = 1; i <= 5; i++) {
            journal.append(new Row(i, "r" + i));
        }
        sink.failure = new RuntimeException("库不可用");
        try {
            journal.flush();
            fail("写失败必须抛");
        } catch (RuntimeException expected) {
            assertEquals("库不可用", expected.getMessage());
        }
        assertEquals(5, journal.pendingCount());
        assertEquals(0, sink.written.size());

        journal.flush();
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), ids(sink.written));
        assertEquals(0, journal.pendingCount());
    }

    @Test
    public void queueFullSpillsToOutbox() throws Exception {
        FakeSink sink = new FakeSink();
        Outbox<Row> outbox = newOutbox();
        try {
            AppendOnlyJournal<Row> journal = new AppendOnlyJournal<>(TABLE, sink, CODEC, 2, 2, outbox);
            for (int i = 1; i <= 5; i++) {
                journal.append(new Row(i, "r" + i));
            }
            assertEquals(5, journal.pendingCount());
            assertEquals(3, outbox.pendingRows());

            journal.flush();
            assertEquals(Set.of(1L, 2L, 3L, 4L, 5L), new HashSet<>(ids(sink.written)));
            assertEquals(0, journal.pendingCount());
            assertEquals(0, outbox.pendingRows());
        } finally {
            outbox.close();
        }
    }

    @Test
    public void queueFullWithoutOutboxThrows() {
        FakeSink sink = new FakeSink();
        AppendOnlyJournal<Row> journal = new AppendOnlyJournal<>(TABLE, sink, CODEC, 1, 1, null);
        journal.append(new Row(1, "r1"));
        try {
            journal.append(new Row(2, "r2"));
            fail("队列满且没有 outbox 时必须显式失败");
        } catch (JournalOverflowException expected) {
            assertEquals(TABLE, expected.table());
            assertEquals(1, expected.capacity());
            assertEquals(false, expected.outboxConfigured());
        }
        assertEquals(1, journal.droppedCount());
        assertEquals(1, journal.pendingCount());
    }

    @Test
    public void snapshotPendingRoundTrips() {
        FakeSink sink = new FakeSink();
        AppendOnlyJournal<Row> journal = new AppendOnlyJournal<>(TABLE, sink, CODEC, 10, 2, null);
        for (int i = 1; i <= 3; i++) {
            journal.append(new Row(i, "r" + i));
        }
        List<Map<String, Object>> snapshot = journal.snapshotPending();
        assertEquals(3, snapshot.size());

        AppendOnlyJournal<Row> restored = new AppendOnlyJournal<>(TABLE, sink, CODEC, 10, 2, null);
        assertEquals(3, restored.restorePending(snapshot));
        assertEquals(3, restored.pendingCount());
        restored.flush();
        assertEquals(List.of(1L, 2L, 3L), ids(sink.written));
    }

    @Test
    public void onFlushedFiresOnlyAfterSuccessfulWrite() {
        FakeSink sink = new FakeSink();
        AppendOnlyJournal<Row> journal = new AppendOnlyJournal<>(TABLE, sink, CODEC, 10, 2, null);
        List<Long> flushed = new ArrayList<>();
        journal.onFlushed(batch -> batch.forEach(row -> flushed.add(row.id())));
        journal.append(new Row(1, "r1"));

        sink.failure = new RuntimeException("库不可用");
        try {
            journal.flush();
            fail("写失败必须抛");
        } catch (RuntimeException expected) {
            assertTrue("写失败时不能通知「已落库」", flushed.isEmpty());
        }
        journal.flush();
        assertEquals("写成功后才通知", List.of(1L), flushed);
    }

    @Test
    public void outboxSurvivesRestartAndReplays() throws Exception {
        java.nio.file.Path directory = java.nio.file.Files.createTempDirectory("outbox-restart");
        try {
            // 第一个「进程」：库不可用 → 队列满溢出到 outbox；然后崩溃（内存里的行丢失，outbox 的留下）。
            FakeSink firstSink = new FakeSink();
            Outbox<Row> firstOutbox = new Outbox<>(directory, "j", CODEC, 4_096L, 1_048_576L);
            AppendOnlyJournal<Row> first = new AppendOnlyJournal<>(TABLE, firstSink, CODEC, 1, 1,
                    firstOutbox);
            first.append(new Row(1, "r1")); // 队列
            first.append(new Row(2, "r2")); // 溢出
            first.append(new Row(3, "r3")); // 溢出
            firstOutbox.close();

            // 第二个「进程」：同一个 outbox 目录 → 启动扫描到未回放的行 → flush 自动回放。
            FakeSink secondSink = new FakeSink();
            Outbox<Row> secondOutbox = new Outbox<>(directory, "j", CODEC, 4_096L, 1_048_576L);
            try {
                AppendOnlyJournal<Row> second = new AppendOnlyJournal<>(TABLE, secondSink, CODEC,
                        10, 10, secondOutbox);
                assertEquals("启动时扫描到 outbox 里未回放的行", 2, second.pendingCount());
                second.flush();
                assertEquals(List.of(2L, 3L), ids(secondSink.written));
                assertEquals(0, second.pendingCount());
                assertEquals(0, secondOutbox.pendingRows());
            } finally {
                secondOutbox.close();
            }
        } finally {
            try (var files = java.nio.file.Files.list(directory)) {
                for (java.nio.file.Path file : (Iterable<java.nio.file.Path>) files::iterator) {
                    java.nio.file.Files.deleteIfExists(file);
                }
            }
            java.nio.file.Files.deleteIfExists(directory);
        }
    }

    private Outbox<Row> newOutbox() throws Exception {
        return new Outbox<>(java.nio.file.Files.createTempDirectory("outbox-journal"), "j",
                CODEC, 4_096L, 1_048_576L);
    }

    private static List<Long> ids(List<Row> rows) {
        List<Long> ids = new ArrayList<>(rows.size());
        for (Row row : rows) {
            ids.add(row.id());
        }
        return ids;
    }

    /** 行类型。 */
    private record Row(long id, String text) {
    }

    /**
     * 编解码：<b>数字按 {@link Number} 读</b> —— JSON 解析回来是 {@code Double}，
     * 直接强转 {@code Long} 会 {@code ClassCastException}（这正是 outbox 回放最容易踩的坑）。
     */
    private static final JournalCodec<Row> CODEC = new JournalCodec<>() {

        @Override
        public Map<String, Object> encode(Row row) {
            return Map.of("id", row.id(), "text", row.text());
        }

        @Override
        public Row decode(Map<String, Object> row) {
            return new Row(((Number) row.get("id")).longValue(), String.valueOf(row.get("text")));
        }
    };

    private static final class FakeSink implements JournalSink<Row> {

        private final List<Row> written = new ArrayList<>();

        private final List<Integer> batchSizes = new ArrayList<>();

        private RuntimeException failure;

        @Override
        public void write(List<Row> batch) {
            RuntimeException fail = failure;
            if (fail != null) {
                failure = null;
                throw fail;
            }
            written.addAll(batch);
            batchSizes.add(batch.size());
        }
    }
}
