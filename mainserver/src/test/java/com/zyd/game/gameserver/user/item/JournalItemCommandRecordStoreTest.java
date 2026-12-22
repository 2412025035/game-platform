package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.append.JournalSink;

/**
 * {@link JournalItemCommandRecordStore}：<b>判重先看内存、落库后回落到库、同键不同载荷拒绝</b>。
 *
 * <p>为什么「内存」这一层不能省：命令记录是异步落库的，刚执行完还在队列里的命令，
 * 若判重只查库就会查不到 → 重发一次。为什么「落库后要回落」：内存只保留未落库的部分，
 * 落库之后的重试由库回答（重启后也一样）。
 */
public class JournalItemCommandRecordStoreTest {

    private RecordingSink sink;
    private AppendOnlyJournal<CommandRow> journal;
    private MapReader reader;
    private JournalItemCommandRecordStore store;

    @Before
    public void setUp() {
        PlatformWriteModes.ensureRegistered();
        sink = new RecordingSink();
        journal = new AppendOnlyJournal<>("user_item_command", sink, CommandRow.CODEC, 100, 10, null);
        reader = new MapReader(sink.db);
        store = new JournalItemCommandRecordStore(journal, reader);
    }

    @Test
    public void saveThenFindHitsMemoryWithoutQueryingTheDatabase() {
        store.save(record("c1", 7L, "d1"));

        Optional<ItemCommandRecordStore.Record> found = store.find(7L, "c1");
        assertTrue(found.isPresent());
        assertEquals("d1", found.orElseThrow().payloadDigest());
        assertEquals("未落库的命令必须由内存回答，不能查库", 0, reader.findCalls);
        assertEquals(1, store.recentCount());
    }

    @Test
    public void afterFlushFindFallsBackToTheDatabase() {
        store.save(record("c1", 7L, "d1"));
        journal.flush();

        assertEquals("落库后内存里不再保留", 0, store.recentCount());
        Optional<ItemCommandRecordStore.Record> found = store.find(7L, "c1");
        assertTrue(found.isPresent());
        assertEquals("这时应该查库（重启后的重试也走这条路）", 1, reader.findCalls);
    }

    @Test
    public void operatorAndReasonSurviveJournalRoundTrip() {
        store.save(new ItemCommandRecordStore.Record("c-op", 7L, "d1", "SUCCESS", 1_700_000_000_000L,
                "gm-alice", "RECLAIM"));

        journal.flush();

        Optional<ItemCommandRecordStore.Record> found = store.find(7L, "c-op");
        assertTrue(found.isPresent());
        assertEquals("gm-alice", found.orElseThrow().operator());
        assertEquals("RECLAIM", found.orElseThrow().reason());
    }

    @Test
    public void sameCommandIdWithDifferentPayloadIsRejected() {
        store.save(record("c1", 7L, "d1"));
        try {
            store.save(record("c1", 7L, "d2"));
            fail("同键不同载荷必须拒绝：命令身份不能被复用");
        } catch (ItemCommandConflictException expected) {
            assertTrue(expected.getMessage().contains("c1"));
        }
    }

    @Test
    public void saveTwiceWithTheSamePayloadQueuesOnlyOnce() {
        store.save(record("c1", 7L, "d1"));
        store.save(record("c1", 7L, "d1"));
        assertEquals("重复 save 不该白占队列", 1, journal.pendingCount());
    }

    @Test
    public void findRejectsBlankCommandId() {
        try {
            store.find(7L, " ");
            fail("空 commandId 必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("commandId"));
        }
    }

    private static ItemCommandRecordStore.Record record(String commandId, long userId, String digest) {
        return new ItemCommandRecordStore.Record(commandId, userId, digest, "SUCCESS", 1_700_000_000_000L, "", "");
    }

    /** 批量写入口：把行登记进「库」。 */
    private static final class RecordingSink implements JournalSink<CommandRow> {

        private final Map<String, ItemCommandRecordStore.Record> db = new ConcurrentHashMap<>();

        @Override
        public void write(List<CommandRow> batch) {
            for (CommandRow row : batch) {
                db.put(row.commandId(), new ItemCommandRecordStore.Record(row.commandId(),
                        row.userId(), row.payloadDigest(), row.result(), row.createdAtMs(),
                        row.operator(), row.reason()));
            }
        }
    }

    /** 只读的「库」：find 查 map，save 不该被调用。 */
    private static final class MapReader implements ItemCommandRecordStore {

        private final Map<String, Record> db;

        private int findCalls;

        private MapReader(Map<String, Record> db) {
            this.db = db;
        }

        @Override
        public Optional<Record> find(long userId, String commandId) {
            findCalls++;
            Record record = db.get(commandId);
            return record != null && record.userId() == userId ? Optional.of(record) : Optional.empty();
        }

        @Override
        public void save(Record record) {
            throw new UnsupportedOperationException("日志版实现不该走这里");
        }
    }
}
